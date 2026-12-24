package systems.glam.services.state;

import org.junit.jupiter.api.Test;
import software.sava.core.accounts.PublicKey;
import software.sava.core.encoding.ByteUtil;
import software.sava.rpc.json.http.response.AccountInfo;
import software.sava.rpc.json.http.response.Context;
import systems.glam.sdk.GlamAccounts;
import systems.glam.sdk.GlamEnv;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.AccountType;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.DelegateAcl;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.IntegrationAcl;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.StateAccount;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;

import static org.junit.jupiter.api.Assertions.*;

final class MinGlamStateAccountTests {

  private static final PublicKey STATE_ACCOUNT_KEY = PublicKey.fromBase58Encoded("3H7XbyVaYusyzQCncfRSBx3zgvfmjGG7wrr3ARtXF1o7");

  private static final String STATE_B64 = """
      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AAAAAAAAAAAAgFEBAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACw4AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAgFEBAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAgFEBAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACw4AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAgFEBAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA==
      """.stripTrailing();

  static byte[] fixtureData() {
    return Base64.getDecoder().decode(STATE_B64);
  }

  @Test
  void minStateAccountSerialization() {
    final byte[] stateAccountData = fixtureData();
    final var stateAccount = StateAccount.read(STATE_ACCOUNT_KEY, stateAccountData);
    validateStateAccount(stateAccount);

    // fixed non-zero slot: a wall-clock value here makes the asserted input
    // wander per run, and a zero one hides "slot mutated to 0" mutants
    long slot = 337_845_331L;
    var accountInfo = new AccountInfo<>(
        stateAccount._address(),
        new Context(slot, null),
        false,
        0,
        GlamAccounts.MAIN_NET.protocolProgram(),
        BigInteger.ZERO,
        0,
        stateAccountData
    );
    final var minStateAccount = MinGlamStateAccount.createRecord(accountInfo);
    assertEquals(slot, minStateAccount.slot());
    assertEquals(stateAccount.accountType(), minStateAccount.accountType());
    assertEquals(stateAccount.baseAssetMint(), minStateAccount.baseAssetMint());
    assertEquals(stateAccount.baseAssetDecimals(), minStateAccount.baseAssetDecimals());

    final var sortedAssets = Arrays.copyOf(stateAccount.assets(), stateAccount.assets().length);
    Arrays.sort(sortedAssets);
    assertArrayEquals(sortedAssets, minStateAccount.assets());

    final var sortedExternalPositions = Arrays.copyOf(stateAccount.externalPositions(), stateAccount.externalPositions().length);
    Arrays.sort(sortedExternalPositions);
    assertArrayEquals(sortedExternalPositions, minStateAccount.externalPositions());

    final var expectedDelegates = Arrays.stream(stateAccount.delegateAcls())
        .map(DelegateAcl::pubkey)
        .toArray(PublicKey[]::new);
    assertArrayEquals(expectedDelegates, minStateAccount.delegates());

    assertEquals(stateAccount.assets().length, minStateAccount.numAssets());
    assertEquals(
        stateAccount.assets().length + stateAccount.externalPositions().length,
        minStateAccount.numAccounts()
    );
    for (final var asset : sortedAssets) {
      assertFalse(minStateAccount.doesNotContainsAsset(asset));
    }
    assertTrue(minStateAccount.doesNotContainsAsset(GlamAccounts.MAIN_NET.protocolProgram()));

    final var solana = software.sava.core.accounts.SolanaAccounts.MAIN_NET;
    assertEquals(0, minStateAccount.baseAssetTokenProgram());
    assertEquals(solana.tokenProgram(), minStateAccount.tokenProgram(solana));
    final var token2022State = new MinGlamStateAccount(
        1L, new byte[0], GlamEnv.PRODUCTION, AccountType.TokenizedVault,
        true, 0, 6, 1, new PublicKey[0],
        new ProtocolIntegration[0],
        new PublicKey[0], new PublicKey[0]
    );
    assertEquals(solana.token2022Program(), token2022State.tokenProgram(solana));
    assertEquals(0, token2022State.numAccounts());

    final byte[] serialized = minStateAccount.serialize();
    final var deserialized = MinGlamStateAccount.deserialize(GlamEnv.PRODUCTION, serialized);
    assertEquals(minStateAccount, deserialized);

    assertEquals(slot, deserialized.slot());
    validateBaseNotChanged(minStateAccount, deserialized);
    assertArrayEquals(minStateAccount.assets(), deserialized.assets());
//    assertArrayEquals(minStateAccount.assetBytes(), deserialized.assetBytes());
    assertArrayEquals(minStateAccount.delegates(), deserialized.delegates());
    assertArrayEquals(minStateAccount.externalPositions(), deserialized.externalPositions());
//    assertArrayEquals(minStateAccount.externalPositionsBytes(), deserialized.externalPositionsBytes());

    accountInfo = new AccountInfo<>(
        STATE_ACCOUNT_KEY,
        new Context(slot, null),
        false,
        0,
        GlamAccounts.MAIN_NET.protocolProgram(),
        BigInteger.ZERO,
        0,
        null
    );
    assertNull(minStateAccount.createIfChanged(accountInfo));

    accountInfo = new AccountInfo<>(
        STATE_ACCOUNT_KEY,
        new Context(slot + 1, null),
        false,
        0,
        GlamAccounts.MAIN_NET.protocolProgram(),
        BigInteger.ZERO,
        0,
        stateAccountData
    );
    assertNull(minStateAccount.createIfChanged(accountInfo));

    final var changedAssets = stateAccount.assets().clone();
    // Replace an asset which is not the base asset: the base asset has to stay a member of the
    // vector, or the account is the malformed one MinGlamStateAccountMalformedTests covers and
    // createIfChanged rejects it outright rather than reporting a change.
    int changedAssetIndex = -1;
    for (int i = 0; i < changedAssets.length; ++i) {
      if (!changedAssets[i].equals(stateAccount.baseAssetMint())) {
        changedAssetIndex = i;
        break;
      }
    }
    assertTrue(changedAssetIndex >= 0, "the fixture needs an asset which is not the base asset");
    changedAssets[changedAssetIndex] = PublicKey.fromBase58Encoded("11111111111111111111111111111111");
    final var stateAccountWithChangedAssets = new StateAccount(
        stateAccount._address(),
        stateAccount.discriminator(),
        stateAccount.accountType(),
        stateAccount.enabled(),
        stateAccount.vault(),
        stateAccount.owner(),
        stateAccount.portfolioManagerName(),
        stateAccount.created(),
        stateAccount.baseAssetMint(),
        stateAccount.baseAssetDecimals(),
        stateAccount.baseAssetTokenProgram(),
        stateAccount.name(),
        stateAccount.timelockDuration(),
        stateAccount.timelockExpiresAt(),
        stateAccount.mint(),
        changedAssets,
        stateAccount.integrationAcls(),
        stateAccount.delegateAcls(),
        stateAccount.externalPositions(),
        stateAccount.pricedProtocols(),
        stateAccount.params()
    );

    byte[] data = stateAccountWithChangedAssets.write();
    ++slot;
    accountInfo = new AccountInfo<>(
        STATE_ACCOUNT_KEY,
        new Context(slot, null),
        false,
        0,
        GlamAccounts.MAIN_NET.protocolProgram(),
        BigInteger.ZERO,
        0,
        data
    );
    var changed = minStateAccount.createIfChanged(accountInfo);
    assertNotNull(changed);
    assertEquals(slot, changed.slot());
    validateBaseNotChanged(minStateAccount, deserialized);
    Arrays.sort(changedAssets);
    assertArrayEquals(changedAssets, changed.assets());
    assertArrayEquals(minStateAccount.delegates(), changed.delegates());
    assertArrayEquals(minStateAccount.externalPositions(), changed.externalPositions());
//    assertArrayEquals(minStateAccount.externalPositionsBytes(), changed.externalPositionsBytes());

    final var changedExternalPositions = stateAccount.externalPositions().clone();
    changedExternalPositions[0] = PublicKey.fromBase58Encoded("11111111111111111111111111111111");
    final var stateAccountWithChangedPositions = new StateAccount(
        stateAccount._address(),
        stateAccount.discriminator(),
        stateAccount.accountType(),
        stateAccount.enabled(),
        stateAccount.vault(),
        stateAccount.owner(),
        stateAccount.portfolioManagerName(),
        stateAccount.created(),
        stateAccount.baseAssetMint(),
        stateAccount.baseAssetDecimals(),
        stateAccount.baseAssetTokenProgram(),
        stateAccount.name(),
        stateAccount.timelockDuration(),
        stateAccount.timelockExpiresAt(),
        stateAccount.mint(),
        stateAccount.assets(),
        stateAccount.integrationAcls(),
        stateAccount.delegateAcls(),
        changedExternalPositions,
        stateAccount.pricedProtocols(),
        stateAccount.params()
    );

    data = stateAccountWithChangedPositions.write();
    ++slot;
    accountInfo = new AccountInfo<>(
        STATE_ACCOUNT_KEY,
        new Context(slot, null),
        false,
        0,
        GlamAccounts.MAIN_NET.protocolProgram(),
        BigInteger.ZERO,
        0,
        data
    );
    changed = minStateAccount.createIfChanged(accountInfo);
    assertNotNull(changed);
    assertEquals(slot, changed.slot());
    validateBaseNotChanged(minStateAccount, deserialized);
    assertArrayEquals(minStateAccount.assets(), changed.assets());
//    assertArrayEquals(minStateAccount.assetBytes(), changed.assetBytes());
    assertArrayEquals(minStateAccount.delegates(), changed.delegates());
    Arrays.sort(changedExternalPositions);
    assertArrayEquals(changedExternalPositions, changed.externalPositions());

    final var changedDelegateAcls = stateAccount.delegateAcls().clone();
    changedDelegateAcls[0] = new DelegateAcl(
        PublicKey.fromBase58Encoded("11111111111111111111111111111111"),
        changedDelegateAcls[0].integrationPermissions(),
        changedDelegateAcls[0].expiresAt()
    );
    final var stateAccountWithChangedDelegates = new StateAccount(
        stateAccount._address(),
        stateAccount.discriminator(),
        stateAccount.accountType(),
        stateAccount.enabled(),
        stateAccount.vault(),
        stateAccount.owner(),
        stateAccount.portfolioManagerName(),
        stateAccount.created(),
        stateAccount.baseAssetMint(),
        stateAccount.baseAssetDecimals(),
        stateAccount.baseAssetTokenProgram(),
        stateAccount.name(),
        stateAccount.timelockDuration(),
        stateAccount.timelockExpiresAt(),
        stateAccount.mint(),
        stateAccount.assets(),
        stateAccount.integrationAcls(),
        changedDelegateAcls,
        stateAccount.externalPositions(),
        stateAccount.pricedProtocols(),
        stateAccount.params()
    );

    data = stateAccountWithChangedDelegates.write();
    ++slot;
    accountInfo = new AccountInfo<>(
        STATE_ACCOUNT_KEY,
        new Context(slot, null),
        false,
        0,
        GlamAccounts.MAIN_NET.protocolProgram(),
        BigInteger.ZERO,
        0,
        data
    );
    changed = minStateAccount.createIfChanged(accountInfo);
    assertNotNull(changed);
    assertEquals(slot, changed.slot());
    validateBaseNotChanged(minStateAccount, deserialized);
    assertArrayEquals(minStateAccount.assets(), changed.assets());
    assertArrayEquals(minStateAccount.externalPositions(), changed.externalPositions());
    final var changedDelegates = Arrays.stream(changedDelegateAcls)
        .map(DelegateAcl::pubkey)
        .toArray(PublicKey[]::new);
    assertArrayEquals(changedDelegates, changed.delegates());
  }

  private static String trimmedAscii(final byte[] bytes) {
    int len = 0;
    while (len < bytes.length && bytes[len] != 0) {
      ++len;
    }
    return new String(bytes, 0, len, StandardCharsets.UTF_8);
  }

  private void validateStateAccount(final StateAccount stateAccount) {
    assertEquals(AccountType.TokenizedVault, stateAccount.accountType());
    assertTrue(stateAccount.enabled());
    assertEquals(PublicKey.fromBase58Encoded("EMou4Rxje9ddgFubx92Grg3doP2vvKrxJiGdyiv6jxQY"), stateAccount.vault());
    assertEquals(PublicKey.fromBase58Encoded("yuru1ARL4bcmSFpufUCdCrF4joamZRui9CawdgE4ZCW"), stateAccount.owner());

    final byte[] expectedPortfolioManagerName = new byte[]{
        89, 83, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
    };
    assertArrayEquals(expectedPortfolioManagerName, stateAccount.portfolioManagerName());

    final var created = stateAccount.created();
    assertNotNull(created);
    assertArrayEquals(new byte[]{(byte) 239, (byte) 191, (byte) 189, (byte) 239, (byte) 191, (byte) 189, 126, 1}, created.key());
    assertEquals(PublicKey.fromBase58Encoded("yuru1ARL4bcmSFpufUCdCrF4joamZRui9CawdgE4ZCW"), created.createdBy());
    assertEquals(1771031674L, created.createdAt());

    assertEquals(PublicKey.fromBase58Encoded("So11111111111111111111111111111111111111112"), stateAccount.baseAssetMint());
    assertEquals(9, stateAccount.baseAssetDecimals());
    assertEquals(0, stateAccount.baseAssetTokenProgram());

    assertEquals("LST Yield", trimmedAscii(stateAccount.name()));
    assertEquals(0, stateAccount.timelockDuration());
    assertEquals(0L, stateAccount.timelockExpiresAt());
    assertEquals(PublicKey.fromBase58Encoded("FNL47CVnjoso6eZPkVi2RSAdCM49HgGbh3P4UrgY3DpR"), stateAccount.mint());

    assertEquals(5, stateAccount.assets().length);
    final PublicKey[] expectedAssets = {
        PublicKey.fromBase58Encoded("So11111111111111111111111111111111111111112"),
        PublicKey.fromBase58Encoded("Dso1bDeDjCQxTrWHqUUi63oBvV7Mdm6WaobLbQ7gnPQ"),
        PublicKey.fromBase58Encoded("jupSoLaHXQiZZTSfEWMTRRgpnyFm8f6sZdosWBjx93v"),
        PublicKey.fromBase58Encoded("BonK1YhkXEGLZzwtcvRTip3gAL9nCeQD7ppZBLXhtTs"),
        PublicKey.fromBase58Encoded("he1iusmfkpAdwvxLNGV8Y1iSbj4rUy6yMhEA3fotn9A")
    };
    assertArrayEquals(expectedAssets, stateAccount.assets());

    final var integrationAcls = stateAccount.integrationAcls();
    assertEquals(6, integrationAcls.length);

    assertEquals(PublicKey.fromBase58Encoded("gstgm1M39mhgnvgyScGUDRwNn5kNVSd97hTtyow1Et5"), integrationAcls[0].integrationProgram());
    assertEquals(1, integrationAcls[0].protocolsBitmask());
    assertEquals(1, integrationAcls[0].protocolPolicies().length);
    assertEquals(1, integrationAcls[0].protocolPolicies()[0].protocolBitflag());
    assertNotNull(integrationAcls[0].protocolPolicies()[0].data());

    assertEquals(PublicKey.fromBase58Encoded("gstgptmbgJVi5f8ZmSRVZjZkDQwqKa3xWuUtD5WmJHz"), integrationAcls[1].integrationProgram());
    assertEquals(7, integrationAcls[1].protocolsBitmask());
    assertEquals(1, integrationAcls[1].protocolPolicies().length);
    assertEquals(4, integrationAcls[1].protocolPolicies()[0].protocolBitflag());
    assertNotNull(integrationAcls[1].protocolPolicies()[0].data());

    assertEquals(PublicKey.fromBase58Encoded("gstgs9nJgX8PmRHWAAEP9H7xT3ZkaPWSGPYbj3mXdTa"), integrationAcls[2].integrationProgram());
    assertEquals(1, integrationAcls[2].protocolsBitmask());
    assertEquals(1, integrationAcls[2].protocolPolicies().length);
    assertEquals(1, integrationAcls[2].protocolPolicies()[0].protocolBitflag());
    assertNotNull(integrationAcls[2].protocolPolicies()[0].data());

    assertEquals(PublicKey.fromBase58Encoded("gstgS4dNeT3BTEQa1aaTS2b8CsAUz1SmwQDGosHSPsw"), integrationAcls[3].integrationProgram());
    assertEquals(7, integrationAcls[3].protocolsBitmask());
    assertEquals(0, integrationAcls[3].protocolPolicies().length);

    assertEquals(PublicKey.fromBase58Encoded("gstgmvM2o7h7GcScvXymH1oFgWskukWWxRHC1UJJ9FJ"), integrationAcls[4].integrationProgram());
    assertEquals(1, integrationAcls[4].protocolsBitmask());
    assertEquals(0, integrationAcls[4].protocolPolicies().length);

    assertEquals(PublicKey.fromBase58Encoded("gstgKa2Gq9wf5hM3DFWx1TvUrGYzDYszyFGq3XBY9Uq"), integrationAcls[5].integrationProgram());
    assertEquals(3, integrationAcls[5].protocolsBitmask());
    assertEquals(1, integrationAcls[5].protocolPolicies().length);
    assertEquals(2, integrationAcls[5].protocolPolicies()[0].protocolBitflag());
    assertNotNull(integrationAcls[5].protocolPolicies()[0].data());

    final var delegateAcls = stateAccount.delegateAcls();
    assertEquals(2, delegateAcls.length);

    assertEquals(PublicKey.fromBase58Encoded("ema1yjj7rwZ64kx6G4z4MVMi8ARqzQgKTN894QjzzsB"), delegateAcls[0].pubkey());
    assertEquals(0L, delegateAcls[0].expiresAt());
    assertEquals(1, delegateAcls[0].integrationPermissions().length);
    assertEquals(PublicKey.fromBase58Encoded("gstgm1M39mhgnvgyScGUDRwNn5kNVSd97hTtyow1Et5"),
        delegateAcls[0].integrationPermissions()[0].integrationProgram()
    );
    assertEquals(1, delegateAcls[0].integrationPermissions()[0].protocolPermissions().length);
    assertEquals(1, delegateAcls[0].integrationPermissions()[0].protocolPermissions()[0].protocolBitflag());
    assertEquals(32L, delegateAcls[0].integrationPermissions()[0].protocolPermissions()[0].permissionsBitmask());

    assertEquals(PublicKey.fromBase58Encoded("HVDx4ijqYDMZF8dM4yFQrQG8cqwkC6LZZ4WgwYa3eLge"), delegateAcls[1].pubkey());
    assertEquals(0L, delegateAcls[1].expiresAt());
    final var ip1 = delegateAcls[1].integrationPermissions();
    assertEquals(4, ip1.length);

    assertEquals(PublicKey.fromBase58Encoded("gstgptmbgJVi5f8ZmSRVZjZkDQwqKa3xWuUtD5WmJHz"), ip1[0].integrationProgram());
    assertEquals(3, ip1[0].protocolPermissions().length);
    assertEquals(1, ip1[0].protocolPermissions()[0].protocolBitflag());
    assertEquals(1L, ip1[0].protocolPermissions()[0].permissionsBitmask());
    assertEquals(2, ip1[0].protocolPermissions()[1].protocolBitflag());
    assertEquals(2L, ip1[0].protocolPermissions()[1].permissionsBitmask());
    assertEquals(4, ip1[0].protocolPermissions()[2].protocolBitflag());
    assertEquals(2L, ip1[0].protocolPermissions()[2].permissionsBitmask());

    assertEquals(PublicKey.fromBase58Encoded("gstgdpMFXKobURsFtStdaMLRSuwdmDUsrndov7kyu9h"), ip1[1].integrationProgram());
    assertEquals(1, ip1[1].protocolPermissions().length);
    assertEquals(1, ip1[1].protocolPermissions()[0].protocolBitflag());
    assertEquals(120L, ip1[1].protocolPermissions()[0].permissionsBitmask());

    assertEquals(PublicKey.fromBase58Encoded("gstgs9nJgX8PmRHWAAEP9H7xT3ZkaPWSGPYbj3mXdTa"), ip1[2].integrationProgram());
    assertEquals(1, ip1[2].protocolPermissions().length);
    assertEquals(1, ip1[2].protocolPermissions()[0].protocolBitflag());
    assertEquals(1L, ip1[2].protocolPermissions()[0].permissionsBitmask());

    assertEquals(PublicKey.fromBase58Encoded("gstgS4dNeT3BTEQa1aaTS2b8CsAUz1SmwQDGosHSPsw"), ip1[3].integrationProgram());
    assertEquals(3, ip1[3].protocolPermissions().length);
    assertEquals(1, ip1[3].protocolPermissions()[0].protocolBitflag());
    assertEquals(32L, ip1[3].protocolPermissions()[0].permissionsBitmask());
    assertEquals(2, ip1[3].protocolPermissions()[1].protocolBitflag());
    assertEquals(32L, ip1[3].protocolPermissions()[1].permissionsBitmask());
    assertEquals(4, ip1[3].protocolPermissions()[2].protocolBitflag());
    assertEquals(32L, ip1[3].protocolPermissions()[2].permissionsBitmask());

    assertEquals(2, stateAccount.externalPositions().length);
    final PublicKey[] expectedExternalPositions = {
        PublicKey.fromBase58Encoded("GEo563G1h7DA4byBP1mwzJDRpr3XdUdJR8LxWEqWTDWM"),
        PublicKey.fromBase58Encoded("ENyABtr2rUKYV9FEZnkcEqki3kVcGS1BvhH7o9BFBxSZ")
    };
    assertArrayEquals(expectedExternalPositions, stateAccount.externalPositions());

    assertEquals(0, stateAccount.pricedProtocols().length);

    assertEquals(4, stateAccount.params().length);
    assertEquals(1, stateAccount.params()[0].length);
    assertEquals(5, stateAccount.params()[1].length);
    assertEquals(0, stateAccount.params()[2].length);
    assertEquals(0, stateAccount.params()[3].length);
  }

  private void validateBaseNotChanged(final MinGlamStateAccount expected, final MinGlamStateAccount minStateAccount) {
    assertEquals(expected.accountType(), minStateAccount.accountType());
    assertEquals(expected.baseAssetIndex(), minStateAccount.baseAssetIndex());
    assertEquals(expected.baseAssetMint(), minStateAccount.baseAssetMint());
    assertEquals(expected.baseAssetDecimals(), minStateAccount.baseAssetDecimals());
  }

  static AccountInfo<byte[]> accountInfo(final long slot, final byte[] data) {
    return new AccountInfo<>(
        STATE_ACCOUNT_KEY, new Context(slot, null), false, 0,
        GlamAccounts.MAIN_NET.protocolProgram(), BigInteger.ZERO, 0, data
    );
  }

  @Test
  void aParsedAccountReportsItsEnabledFlag() {
    final byte[] data = fixtureData();
    assertTrue(StateAccount.read(STATE_ACCOUNT_KEY, data).enabled(), "fixture should be enabled");
    final var enabled = MinGlamStateAccount.createRecord(accountInfo(100L, data));
    assertFalse(enabled.disabled());
    assertFalse(MinGlamStateAccount.deserialize(GlamEnv.PRODUCTION, enabled.serialize()).disabled());

    data[StateAccount.ENABLED_OFFSET] = 0;
    assertFalse(StateAccount.read(STATE_ACCOUNT_KEY, data).enabled());
    final var disabled = MinGlamStateAccount.createRecord(accountInfo(100L, data));
    assertTrue(disabled.disabled());
    assertTrue(MinGlamStateAccount.deserialize(GlamEnv.PRODUCTION, disabled.serialize()).disabled());
  }

  /// Equality and hashing read the integrations in order, so the order on chain must not show.
  @Test
  void theParseSortsTheIntegrationAcls() {
    final byte[] data = fixtureData();
    final var onChain = Arrays.stream(StateAccount.read(STATE_ACCOUNT_KEY, data).integrationAcls())
        .map(IntegrationAcl::integrationProgram)
        .toArray(PublicKey[]::new);
    final var sorted = onChain.clone();
    Arrays.sort(sorted);
    assertFalse(Arrays.equals(sorted, onChain), "the fixture's integrations must need sorting");

    final var parsed = Arrays.stream(MinGlamStateAccount.createRecord(accountInfo(100L, data)).protocolIntegrations())
        .map(ProtocolIntegration::integrationProgram)
        .toArray(PublicKey[]::new);
    assertArrayEquals(sorted, parsed);
  }

  /// An update reparses a changed external-positions section and must hand it back sorted, as
  /// the parse does: equality and hashing read the array in that order. The changed set is
  /// written in descending order so the reparse has something to sort, and the parse of the
  /// same bytes is the oracle.
  @Test
  void anUpdateSortsAChangedExternalPositionsSectionLikeTheParse() {
    final byte[] data = fixtureData();
    final var witness = MinGlamStateAccount.createRecord(accountInfo(100L, data));
    final var positions = witness.externalPositions().clone();
    assertTrue(positions.length >= 2, "the fixture must carry two external positions");
    positions[0] = PublicKey.fromBase58Encoded("11111111111111111111111111111111");
    Arrays.sort(positions, Comparator.reverseOrder());
    final var ascending = positions.clone();
    Arrays.sort(ascending);
    assertFalse(Arrays.equals(ascending, positions), "the written order must need sorting");

    final byte[] update = data.clone();
    int offset = MinGlamStateAccountMalformedTests.externalPositionsCountOffset(update) + Integer.BYTES;
    for (final var position : positions) {
      System.arraycopy(position.toByteArray(), 0, update, offset, PublicKey.PUBLIC_KEY_LENGTH);
      offset += PublicKey.PUBLIC_KEY_LENGTH;
    }

    final var changed = witness.createIfChanged(accountInfo(101L, update));
    assertNotNull(changed);
    assertArrayEquals(
        MinGlamStateAccount.createRecord(accountInfo(101L, update)).externalPositions(),
        changed.externalPositions()
    );
    assertArrayEquals(ascending, changed.externalPositions());
  }

  /// createIfChanged reparses only the sections whose bytes moved and reuses
  /// the previous record's arrays for the rest — by identity, not by copy.
  /// Content assertions cannot tell a reuse from a reparse, so these pin the
  /// instances.
  @Test
  void createIfChangedReusesUnchangedSectionsByIdentity() {
    final byte[] data = fixtureData();
    final var stateAccount = StateAccount.read(STATE_ACCOUNT_KEY, data);
    final var minStateAccount = MinGlamStateAccount.createRecord(accountInfo(100L, data));

    // the enabled flag lives outside every section: flipping it alone must
    // produce a change that reuses all four section arrays untouched
    final byte[] disabledData = data.clone();
    assertEquals(1, disabledData[StateAccount.ENABLED_OFFSET], "fixture should be enabled");
    disabledData[StateAccount.ENABLED_OFFSET] = 0;
    final var disabled = minStateAccount.createIfChanged(accountInfo(101L, disabledData));
    assertNotNull(disabled);
    assertTrue(disabled.disabled());
    assertSame(minStateAccount.assets(), disabled.assets());
    assertSame(minStateAccount.protocolIntegrations(), disabled.protocolIntegrations());
    assertSame(minStateAccount.delegates(), disabled.delegates());
    assertSame(minStateAccount.externalPositions(), disabled.externalPositions());

    // a changed integration ACL reparses that section and only that section
    final var changedAcls = stateAccount.integrationAcls().clone();
    final var firstAcl = changedAcls[0];
    changedAcls[0] = new systems.glam.sdk.idl.programs.glam.protocol.gen.types.IntegrationAcl(
        firstAcl.integrationProgram(), firstAcl.protocolsBitmask() ^ 1, firstAcl.protocolPolicies()
    );
    final var changedIntegrations = new StateAccount(
        stateAccount._address(), stateAccount.discriminator(), stateAccount.accountType(),
        stateAccount.enabled(), stateAccount.vault(), stateAccount.owner(),
        stateAccount.portfolioManagerName(), stateAccount.created(), stateAccount.baseAssetMint(),
        stateAccount.baseAssetDecimals(), stateAccount.baseAssetTokenProgram(), stateAccount.name(),
        stateAccount.timelockDuration(), stateAccount.timelockExpiresAt(), stateAccount.mint(),
        stateAccount.assets(), changedAcls, stateAccount.delegateAcls(),
        stateAccount.externalPositions(), stateAccount.pricedProtocols(), stateAccount.params()
    );
    final var integrationsChanged = minStateAccount.createIfChanged(accountInfo(102L, changedIntegrations.write()));
    assertNotNull(integrationsChanged);
    assertNotSame(minStateAccount.protocolIntegrations(), integrationsChanged.protocolIntegrations());
    assertSame(minStateAccount.assets(), integrationsChanged.assets());
    assertSame(minStateAccount.delegates(), integrationsChanged.delegates());
    assertSame(minStateAccount.externalPositions(), integrationsChanged.externalPositions());
    assertEquals(minStateAccount.enabled(), integrationsChanged.enabled());
  }

  /// The other assets keep their bytes and their places, so only the number of them tells the two
  /// accounts apart.
  @Test
  void anAssetAppendedOrTakenOffTheEndIsAChange() {
    final byte[] data = fixtureData();
    final var witness = MinGlamStateAccount.createRecord(accountInfo(100L, data));
    final var assets = witness.assets();
    final byte[] key = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    Arrays.fill(key, (byte) 0xFF);
    final var added = PublicKey.createPubKey(key);

    final int toAssets = StateAccount.ASSETS_OFFSET + Integer.BYTES + (assets.length * PublicKey.PUBLIC_KEY_LENGTH);
    final byte[] grown = new byte[data.length + key.length];
    System.arraycopy(data, 0, grown, 0, toAssets);
    System.arraycopy(key, 0, grown, toAssets, key.length);
    System.arraycopy(data, toAssets, grown, toAssets + key.length, data.length - toAssets);
    ByteUtil.putInt32LE(grown, StateAccount.ASSETS_OFFSET, assets.length + 1);

    final var appended = witness.createIfChanged(accountInfo(101L, grown));
    assertNotNull(appended);
    assertEquals(assets.length + 1, appended.numAssets());
    assertFalse(appended.doesNotContainsAsset(added));
    assertSame(witness.protocolIntegrations(), appended.protocolIntegrations());

    final var takenOff = appended.createIfChanged(accountInfo(102L, data));
    assertNotNull(takenOff);
    assertArrayEquals(assets, takenOff.assets());
  }

  @Test
  void immutableBaseFieldsChangingIsAnError() {
    final byte[] data = fixtureData();
    final var minStateAccount = MinGlamStateAccount.createRecord(accountInfo(100L, data));

    // base asset decimals feed share-price math; a change is corruption, not
    // an update
    final byte[] changedDecimals = data.clone();
    changedDecimals[StateAccount.BASE_ASSET_DECIMALS_OFFSET] ^= 1;
    final var decimalsError = assertThrows(
        IllegalStateException.class,
        () -> minStateAccount.createIfChanged(accountInfo(101L, changedDecimals))
    );
    assertTrue(decimalsError.getMessage().contains("decimals"), decimalsError.getMessage());

    final byte[] changedBaseAsset = data.clone();
    changedBaseAsset[StateAccount.BASE_ASSET_MINT_OFFSET] ^= 1;
    final var baseAssetError = assertThrows(
        IllegalStateException.class,
        () -> minStateAccount.createIfChanged(accountInfo(101L, changedBaseAsset))
    );
    assertTrue(baseAssetError.getMessage().contains("Base asset changed"), baseAssetError.getMessage());
  }
}
