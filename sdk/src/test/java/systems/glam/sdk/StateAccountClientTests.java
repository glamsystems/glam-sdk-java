package systems.glam.sdk;

import org.junit.jupiter.api.Test;
import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.SolanaAccounts;
import software.sava.core.accounts.sysvar.Clock;
import software.sava.rpc.json.http.response.AccountInfo;
import software.sava.rpc.json.http.response.Context;
import systems.glam.sdk.idl.programs.glam.mint.gen.GlamMintPDAs;
import systems.glam.sdk.idl.programs.glam.protocol.gen.GlamProtocolConstants;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.*;
import systems.glam.sdk.idl.programs.glam.spl.gen.ExtSplConstants;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;
import static software.sava.core.accounts.PublicKey.fromBase58Encoded;

final class StateAccountClientTests {

  private static final PublicKey FEE_PAYER = fromBase58Encoded("F1oQY1jbdiJyxxeeuMBF2NsUckboyWo6TSXNqzJbrhxs");
  private static final PublicKey STATE_KEY = fromBase58Encoded("9fkan2jCsS7Xq3fLqgxgZT5pDCbj2MhQ5MAoEKSHrcAT");
  private static final PublicKey DELEGATE = fromBase58Encoded("ema1yjj7rwZ64kx6G4z4MVMi8ARqzQgKTN894QjzzsB");
  private static final PublicKey BASE_ASSET_MINT = fromBase58Encoded("So11111111111111111111111111111111111111112");

  private static final PublicKey VAULT = fromBase58Encoded("EMou4Rxje9ddgFubx92Grg3doP2vvKrxJiGdyiv6jxQY");
  private static final PublicKey OWNER = fromBase58Encoded("yuru1ARL4bcmSFpufUCdCrF4joamZRui9CawdgE4ZCW");

  private static final long NOW = 1_650_000_000L;
  private static final Clock CLOCK = clock(NOW);

  private static final PublicKey MINT_PROGRAM = GlamAccounts.MAIN_NET.mintProgram();
  private static final PublicKey PROTOCOL_PROGRAM = GlamAccounts.MAIN_NET.protocolProgram();
  private static final PublicKey SPL_PROGRAM = GlamAccounts.MAIN_NET.splIntegrationProgram();
  private static final PublicKey KAMINO_PROGRAM = GlamAccounts.MAIN_NET.kaminoIntegrationProgram();

  private static Clock clock(final long unixTimestamp) {
    return new Clock(SolanaAccounts.MAIN_NET.clockSysVar(), 130_000_000L, NOW - 100_000L, 300L, 301L, unixTimestamp);
  }

  private static byte[] fixLength(final String value) {
    return Arrays.copyOf(value.getBytes(US_ASCII), StateAccount.NAME_LEN);
  }

  private static NotifyAndSettle notifyAndSettle(final NoticePeriodType redeemType, final TimeUnit timeUnit) {
    return new NotifyAndSettle(
        ValuationModel.Continuous, false,
        NoticePeriodType.Hard, 11L, 12L, 13L,
        redeemType, 21L, 22L, 23L,
        timeUnit, new byte[NotifyAndSettle.PADDING_LEN]
    );
  }

  private static StateAccount stateAccount(final int baseAssetTokenProgram,
                                           final IntegrationAcl[] integrationAcls,
                                           final DelegateAcl[] delegateAcls,
                                           final NotifyAndSettle notifyAndSettle) {
    final var mintPDA = GlamAccounts.MAIN_NET.mintPDA(STATE_KEY, 0).publicKey();
    return new StateAccount(
        STATE_KEY,
        StateAccount.DISCRIMINATOR,
        AccountType.TokenizedVault,
        true,
        VAULT,
        OWNER,
        fixLength("pm"),
        new CreatedModel(new byte[8], FEE_PAYER, 1_650_000_000L),
        BASE_ASSET_MINT,
        9,
        baseAssetTokenProgram,
        fixLength("Test Vault"),
        0L,
        0L,
        mintPDA,
        new PublicKey[]{BASE_ASSET_MINT},
        integrationAcls,
        delegateAcls,
        new PublicKey[]{FEE_PAYER},
        new PricedProtocol[0],
        new EngineField[][]{{
            // a non-NotifyAndSettle field first: the params scan must filter
            // by value type, not blindly take the first entry
            new EngineField(EngineFieldName.TimelockDuration, new EngineFieldValue.U64(1_000_000L)),
            new EngineField(EngineFieldName.NotifyAndSettle, new EngineFieldValue.NotifyAndSettle(notifyAndSettle))
        }}
    );
  }

  private static IntegrationAcl acl(final PublicKey program, final int bitmask) {
    return new IntegrationAcl(program, bitmask, new ProtocolPolicy[0]);
  }

  // the same-package ProtocolPermissions record shadows the generated type's
  // simple name; alias the generated one
  private static IntegrationPermissions grant(final PublicKey integrationProgram, final long... flagMaskPairs) {
    final var permissions = new systems.glam.sdk.idl.programs.glam.protocol.gen.types.ProtocolPermissions[flagMaskPairs.length >> 1];
    for (int i = 0; i < permissions.length; ++i) {
      permissions[i] = new systems.glam.sdk.idl.programs.glam.protocol.gen.types.ProtocolPermissions(
          (int) flagMaskPairs[i << 1], flagMaskPairs[(i << 1) + 1]
      );
    }
    return new IntegrationPermissions(integrationProgram, permissions);
  }

  private static DelegateAcl delegateAcl(final PublicKey delegate, final IntegrationPermissions... permissions) {
    return delegateAcl(delegate, 0L, permissions);
  }

  private static DelegateAcl delegateAcl(final PublicKey delegate,
                                         final long expiresAt,
                                         final IntegrationPermissions... permissions) {
    return new DelegateAcl(delegate, permissions, expiresAt);
  }

  private static StateAccountClient createClient(final StateAccount stateAccount) {
    return StateAccountClient.createClient(stateAccount, FEE_PAYER);
  }

  private static StateAccount defaultState() {
    return stateAccount(
        0,
        new IntegrationAcl[]{
            acl(KAMINO_PROGRAM, ExtKaminoBitmask.LENDING),
            acl(PROTOCOL_PROGRAM, GlamProtocolConstants.PROTO_JUPITER_SWAP)
        },
        new DelegateAcl[]{
            delegateAcl(
                DELEGATE,
                grant(MINT_PROGRAM, Protocol.MINT.protocolBitFlag(), 32L),
                grant(
                    PROTOCOL_PROGRAM,
                    Protocol.JUPITER_SWAP.protocolBitFlag(), 1L,
                    Protocol.STAKE.protocolBitFlag(), 2L
                ),
                grant(SPL_PROGRAM, ExtSplConstants.PROTO_TOKEN, 1L),
                grant(KAMINO_PROGRAM, Protocol.KAMINO_LENDING.protocolBitFlag(), 40L)
            )
        },
        notifyAndSettle(NoticePeriodType.Soft, TimeUnit.Second)
    );
  }

  // local alias so the kamino bitmask reads as what it is
  private static final class ExtKaminoBitmask {
    static final int LENDING = Protocol.KAMINO_LENDING.protocolBitFlag();
  }

  @Test
  void nullStateAccountsCreateNullClients() {
    assertNull(StateAccountClient.createClient(null, FEE_PAYER));
    assertNull(StateAccountClient.createClient(null, GlamAccountClient.createClient(FEE_PAYER, STATE_KEY)));
  }

  @Test
  void clientReflectsStateAccount() {
    final var client = createClient(defaultState());
    assertEquals("Test Vault", client.name());
    assertEquals(GlamAccounts.MAIN_NET.mintPDA(STATE_KEY, 0).publicKey(), client.mint());
    assertEquals(BASE_ASSET_MINT, client.baseAssetMint());
    assertEquals(9, client.baseAssetDecimals());
    assertArrayEquals(new PublicKey[]{BASE_ASSET_MINT}, client.assets());
    assertArrayEquals(new PublicKey[]{FEE_PAYER}, client.externalPositions());
    assertEquals(STATE_KEY, client.accountClient().vaultAccounts().glamStateKey());

    final var expectedEscrow = GlamMintPDAs.glamEscrowPDA(MINT_PROGRAM, client.mint());
    assertEquals(expectedEscrow.publicKey(), client.escrowAccount().publicKey());
  }

  @Test
  void baseAssetTokenProgramSelection() {
    final var legacy = createClient(defaultState());
    assertEquals(
        legacy.accountClient().solanaAccounts().tokenProgram(),
        legacy.baseAssetTokenProgram()
    );
    final var token2022State = stateAccount(
        1, new IntegrationAcl[0], new DelegateAcl[0],
        notifyAndSettle(NoticePeriodType.Soft, TimeUnit.Second)
    );
    final var token2022 = createClient(token2022State);
    assertEquals(
        token2022.accountClient().solanaAccounts().token2022Program(),
        token2022.baseAssetTokenProgram()
    );
  }

  @Test
  void redeemParametersComeFromNotifyAndSettle() {
    final var client = createClient(defaultState());
    assertEquals(21L, client.redeemNoticePeriod());
    assertEquals(22L, client.redeemSettlementPeriod());
    assertEquals(23L, client.redeemCancellationWindow());
    assertTrue(client.redeemWindowInSeconds());
    assertTrue(client.softRedeem());

    final var hardSlots = createClient(stateAccount(
        0, new IntegrationAcl[0], new DelegateAcl[0],
        notifyAndSettle(NoticePeriodType.Hard, TimeUnit.Slot)
    ));
    assertFalse(hardSlots.redeemWindowInSeconds());
    assertFalse(hardSlots.softRedeem());
  }

  @Test
  void integrationEnabledChecksTheProgramBitmask() {
    final var client = createClient(defaultState());
    assertTrue(client.kaminoLendEnabled());
    // kamino ACL grants lending only
    assertFalse(client.kaminoVaultsEnabled());
    assertTrue(client.jupiterSwapEnabled());
    // an integration with no ACL contributes an empty bitmask
    assertFalse(client.integrationEnabled(SPL_PROGRAM, ExtSplConstants.PROTO_TOKEN));

    // and each helper must go false without its ACL, and vaults true with it
    final var vaultsOnly = createClient(stateAccount(
        0,
        new IntegrationAcl[]{acl(KAMINO_PROGRAM, Protocol.KAMINO_VAULTS.protocolBitFlag())},
        new DelegateAcl[0],
        notifyAndSettle(NoticePeriodType.Soft, TimeUnit.Second)
    ));
    assertTrue(vaultsOnly.kaminoVaultsEnabled());
    assertFalse(vaultsOnly.kaminoLendEnabled());
    assertFalse(vaultsOnly.jupiterSwapEnabled());
  }

  @Test
  void protocolConstantsClasses() {
    assertSame(GlamProtocolConstants.class, Protocol.SYSTEM.constantsClass());
    assertSame(GlamProtocolConstants.class, Protocol.JUPITER_SWAP.constantsClass());
  }

  @Test
  void delegatePermissions() {
    final var client = createClient(defaultState());
    final var unknownDelegate = fromBase58Encoded("HVDx4ijqYDMZF8dM4yFQrQG8cqwkC6LZZ4WgwYa3eLge");
    assertFalse(client.hasPermissions(
        unknownDelegate, Map.of(MINT_PROGRAM, Protocol.MINT.permissions(32L)), CLOCK
    ));

    // exact grant across every adapted integration family
    assertTrue(client.hasPermissions(
        DELEGATE, Map.of(MINT_PROGRAM, Protocol.MINT.permissions(32L)), CLOCK
    ));
    assertTrue(client.hasPermissions(
        DELEGATE, Map.of(PROTOCOL_PROGRAM, Protocol.STAKE.permissions(2L)), CLOCK
    ));
    assertTrue(client.hasPermissions(
        DELEGATE, Map.of(SPL_PROGRAM, Protocol.TOKEN.permissions(1L)), CLOCK
    ));
    // required ⊆ granted passes: kamino grant is 40 (= 32 | 8)
    assertTrue(client.hasPermissions(
        DELEGATE, Map.of(KAMINO_PROGRAM, Protocol.KAMINO_LENDING.permissions(32L)), CLOCK
    ));
    assertTrue(client.hasPermissions(
        DELEGATE, Map.of(KAMINO_PROGRAM, Protocol.KAMINO_LENDING.permissions(8L, 32L)), CLOCK
    ));
    // and multiple requirements at once
    assertTrue(client.hasPermissions(
        DELEGATE,
        Map.of(
            MINT_PROGRAM, Protocol.MINT.permissions(32L),
            KAMINO_PROGRAM, Protocol.KAMINO_LENDING.permissions(32L)
        ), CLOCK
    ));

    // any required bit outside the grant fails, even alongside granted bits
    assertFalse(client.hasPermissions(
        DELEGATE, Map.of(MINT_PROGRAM, Protocol.MINT.permissions(64L)), CLOCK
    ));
    assertFalse(client.hasPermissions(
        DELEGATE, Map.of(KAMINO_PROGRAM, Protocol.KAMINO_LENDING.permissions(32L, 16L)), CLOCK
    ));

    // misses return false rather than throwing: no entry for the integration,
    // and no entry for the protocol within a granted integration
    assertFalse(client.hasPermissions(
        DELEGATE,
        Map.of(PublicKey.NONE, Protocol.MINT.permissions(32L)), CLOCK
    ));
    assertFalse(client.hasPermissions(
        DELEGATE, Map.of(KAMINO_PROGRAM, Protocol.KAMINO_VAULTS.permissions(32L)), CLOCK
    ));
  }

  @Test
  void unknownDelegateIntegrationProgramsAreSkipped() {
    // a real staging account carries a drift ACL although drift support was
    // dropped; stale on-chain ACLs must not fail client construction
    final var driftProgram = fromBase58Encoded("dRiftyHA39MWEi3m9aunc5MzRF1JYuBsbn6VPcn33UH");
    final var state = stateAccount(
        0,
        new IntegrationAcl[0],
        new DelegateAcl[]{
            delegateAcl(
                DELEGATE,
                grant(driftProgram, 1L, 1L),
                grant(MINT_PROGRAM, Protocol.MINT.protocolBitFlag(), 32L)
            )
        },
        notifyAndSettle(NoticePeriodType.Soft, TimeUnit.Second)
    );
    final var client = createClient(state);
    // known grants on the same delegate survive; the unknown one reads absent
    assertTrue(client.hasPermissions(DELEGATE, Map.of(MINT_PROGRAM, Protocol.MINT.permissions(32L)), CLOCK));
    assertFalse(client.hasPermissions(DELEGATE, Map.of(driftProgram, Protocol.MINT.permissions(1L)), CLOCK));
    // the drift grant used kamino's bitflag value: it must not have been
    // adapted as a kamino permission either
    assertFalse(client.hasPermissions(
        DELEGATE, Map.of(driftProgram, Protocol.KAMINO_LENDING.permissions(1L)), CLOCK
    ));
  }

  @Test
  void unknownDelegateProtocolBitsAreSkipped() {
    // a program newer than this SDK can grant a protocol bit no Protocol entry claims, on an
    // integration program the SDK does know: client construction must survive it
    final var mintOnlyDelegate = fromBase58Encoded("HVDx4ijqYDMZF8dM4yFQrQG8cqwkC6LZZ4WgwYa3eLge");
    final var state = stateAccount(
        0,
        new IntegrationAcl[0],
        new DelegateAcl[]{
            delegateAcl(
                DELEGATE,
                // the unknown bit first: decoding must carry on past it
                grant(
                    KAMINO_PROGRAM,
                    Protocol.KAMINO_FARMS.protocolBitFlag() << 1, 3L,
                    Protocol.KAMINO_LENDING.protocolBitFlag(), 40L
                )
            ),
            delegateAcl(mintOnlyDelegate, grant(MINT_PROGRAM, Protocol.MINT.protocolBitFlag() << 1, 32L))
        },
        notifyAndSettle(NoticePeriodType.Soft, TimeUnit.Second)
    );
    final var client = createClient(state);
    // the known grant beside the unknown bit holds
    assertTrue(client.hasPermissions(
        DELEGATE, Map.of(KAMINO_PROGRAM, Protocol.KAMINO_LENDING.permissions(32L)), CLOCK
    ));
    // a delegate granted only an unknown bit holds nothing: fail closed
    assertFalse(client.hasPermissions(
        mintOnlyDelegate, Map.of(MINT_PROGRAM, Protocol.MINT.permissions(32L)), CLOCK
    ));
  }

  private static void assertGranted(final StateAccountClient client,
                                    final PublicKey program,
                                    final Protocol protocol,
                                    final long permission) {
    assertTrue(
        client.hasPermissions(DELEGATE, Map.of(program, protocol.permissions(permission)), CLOCK),
        () -> protocol + " permission " + permission
    );
  }

  private static StateAccountClient createClient(final DelegateAcl... delegateAcls) {
    return createClient(stateAccount(
        0, new IntegrationAcl[0], delegateAcls, notifyAndSettle(NoticePeriodType.Soft, TimeUnit.Second)
    ));
  }

  @Test
  void aProtocolListedTwiceGrantsWhatEitherEntryDoes() {
    final int lending = Protocol.KAMINO_LENDING.protocolBitFlag();
    final var client = createClient(delegateAcl(DELEGATE, grant(KAMINO_PROGRAM, lending, 8L, lending, 32L)));
    assertGranted(client, KAMINO_PROGRAM, Protocol.KAMINO_LENDING, 8L);
    assertGranted(client, KAMINO_PROGRAM, Protocol.KAMINO_LENDING, 32L);
    assertFalse(client.hasPermissions(
        DELEGATE, Map.of(KAMINO_PROGRAM, Protocol.KAMINO_LENDING.permissions(16L)), CLOCK
    ));
  }

  @Test
  void aProgramListedTwiceGrantsWhatEitherEntryDoes() {
    final var client = createClient(delegateAcl(
        DELEGATE,
        grant(KAMINO_PROGRAM, Protocol.KAMINO_LENDING.protocolBitFlag(), 8L),
        grant(KAMINO_PROGRAM, Protocol.KAMINO_VAULTS.protocolBitFlag(), 2L),
        grant(KAMINO_PROGRAM, Protocol.KAMINO_LENDING.protocolBitFlag(), 32L),
        // an entry holding only a protocol bit the SDK does not know takes nothing away
        grant(KAMINO_PROGRAM, Protocol.KAMINO_FARMS.protocolBitFlag() << 1, 3L)
    ));
    assertGranted(client, KAMINO_PROGRAM, Protocol.KAMINO_LENDING, 8L);
    assertGranted(client, KAMINO_PROGRAM, Protocol.KAMINO_LENDING, 32L);
    assertGranted(client, KAMINO_PROGRAM, Protocol.KAMINO_VAULTS, 2L);
    assertFalse(client.hasPermissions(
        DELEGATE, Map.of(KAMINO_PROGRAM, Protocol.KAMINO_VAULTS.permissions(8L)), CLOCK
    ));
  }

  @Test
  void aDelegateListedTwiceHoldsWhatEitherEntryGrants() {
    final var client = createClient(
        delegateAcl(DELEGATE, grant(MINT_PROGRAM, Protocol.MINT.protocolBitFlag(), 32L)),
        delegateAcl(
            DELEGATE,
            grant(MINT_PROGRAM, Protocol.MINT.protocolBitFlag(), 4L),
            grant(SPL_PROGRAM, ExtSplConstants.PROTO_TOKEN, 1L)
        )
    );
    assertGranted(client, MINT_PROGRAM, Protocol.MINT, 32L);
    assertGranted(client, MINT_PROGRAM, Protocol.MINT, 4L);
    assertGranted(client, SPL_PROGRAM, Protocol.TOKEN, 1L);
    assertFalse(client.hasPermissions(DELEGATE, Map.of(MINT_PROGRAM, Protocol.MINT.permissions(64L)), CLOCK));
  }

  @Test
  void aDelegateHoldsNothingOnceItsEntryExpires() {
    final var fulfill = Map.of(MINT_PROGRAM, Protocol.MINT.permissions(32L));
    for (final long expiresAt : new long[]{NOW, NOW - 1, 1L, -5L, Long.MIN_VALUE}) {
      final var client = createClient(delegateAcl(DELEGATE, expiresAt, grant(MINT_PROGRAM, Protocol.MINT.protocolBitFlag(), 32L)));
      assertFalse(client.hasPermissions(DELEGATE, fulfill, CLOCK), () -> "expires at " + expiresAt);
      assertFalse(client.hasPermissions(DELEGATE, Map.of(), CLOCK), () -> "expires at " + expiresAt);
    }
    for (final long expiresAt : new long[]{NOW + 1, 0L, Long.MAX_VALUE}) {
      final var client = createClient(delegateAcl(DELEGATE, expiresAt, grant(MINT_PROGRAM, Protocol.MINT.protocolBitFlag(), 32L)));
      assertTrue(client.hasPermissions(DELEGATE, fulfill, CLOCK), () -> "expires at " + expiresAt);
      assertTrue(client.hasPermissions(DELEGATE, Map.of(), CLOCK), () -> "expires at " + expiresAt);
    }
  }

  @Test
  void aDelegateListedTwiceLosesOnlyWhatTheExpiredEntryGranted() {
    final int mint = Protocol.MINT.protocolBitFlag();
    final var expiring = delegateAcl(DELEGATE, NOW, grant(MINT_PROGRAM, mint, 32L));
    final var fulfill = Map.of(MINT_PROGRAM, Protocol.MINT.permissions(32L));
    final var other = Map.of(MINT_PROGRAM, Protocol.MINT.permissions(4L));
    final var both = Map.of(MINT_PROGRAM, Protocol.MINT.permissions(4L, 32L));
    final var before = clock(NOW - 1);
    for (final long laterExpiry : new long[]{0L, NOW + 1}) {
      final var remaining = delegateAcl(DELEGATE, laterExpiry, grant(MINT_PROGRAM, mint, 4L));
      for (final var client : List.of(createClient(expiring, remaining), createClient(remaining, expiring))) {
        assertTrue(client.hasPermissions(DELEGATE, both, before));

        assertFalse(client.hasPermissions(DELEGATE, both, CLOCK));
        assertFalse(client.hasPermissions(DELEGATE, fulfill, CLOCK));
        assertTrue(client.hasPermissions(DELEGATE, other, CLOCK));
        assertTrue(client.hasPermissions(DELEGATE, Map.of(), CLOCK));
      }
    }
  }

  @Test
  void theStateOwnerHoldsEveryPermission() {
    final var required = Map.of(
        MINT_PROGRAM, Protocol.MINT.permissions(32L),
        KAMINO_PROGRAM, Protocol.KAMINO_LENDING.permissions(-1L)
    );
    for (final var client : List.of(
        createClient(new DelegateAcl[0]),
        createClient(delegateAcl(OWNER, NOW - 1, grant(MINT_PROGRAM, Protocol.MINT.protocolBitFlag(), 32L)))
    )) {
      assertTrue(client.hasPermissions(OWNER, required, CLOCK));
      assertTrue(client.hasPermissions(OWNER, Map.of(), CLOCK));
      for (final var stranger : List.of(VAULT, DELEGATE, FEE_PAYER)) {
        assertFalse(client.hasPermissions(stranger, required, CLOCK));
        assertFalse(client.hasPermissions(stranger, Map.of(), CLOCK));
      }
    }
  }

  @Test
  void aDelegateWhoseGrantsCannotBeReadIsStillADelegate() {
    final int unknownProtocol = Protocol.MINT.protocolBitFlag() << 1;
    final var client = createClient(delegateAcl(DELEGATE, grant(MINT_PROGRAM, unknownProtocol, 32L)));
    assertTrue(client.hasPermissions(DELEGATE, Map.of(), CLOCK));
    assertFalse(client.hasPermissions(DELEGATE, Map.of(MINT_PROGRAM, Protocol.MINT.permissions(32L)), CLOCK));
  }

  /// `check_owner_or_delegate` of the GLAM protocol program's state/auth.rs.
  private static boolean programAcceptsSigner(final StateAccount state, final PublicKey signer, final long now) {
    if (signer.equals(state.owner())) {
      return true;
    }
    for (final var acl : state.delegateAcls()) {
      if (acl.pubkey().equals(signer) && (acl.expiresAt() == 0 || acl.expiresAt() > now)) {
        return true;
      }
    }
    return false;
  }

  /// `check_access_any` of the GLAM protocol program's state/auth.rs.
  private static boolean programAcceptsPermission(final StateAccount state,
                                                  final PublicKey signer,
                                                  final PublicKey program,
                                                  final int protocolBitFlag,
                                                  final long permission,
                                                  final long now) {
    if (signer.equals(state.owner())) {
      return true;
    }
    for (final var acl : state.delegateAcls()) {
      if (acl.pubkey().equals(signer) && (acl.expiresAt() == 0 || acl.expiresAt() > now)) {
        for (final var integration : acl.integrationPermissions()) {
          if (integration.integrationProgram().equals(program)) {
            for (final var protocol : integration.protocolPermissions()) {
              if (protocol.protocolBitflag() == protocolBitFlag && (protocol.permissionsBitmask() & permission) != 0) {
                return true;
              }
            }
          }
        }
      }
    }
    return false;
  }

  private static final long[] PERMISSIONS = {1L, 1L << 40, Long.MIN_VALUE};

  private static long randomMask(final Random random) {
    long mask = 0;
    for (final long permission : PERMISSIONS) {
      if (random.nextBoolean()) {
        mask |= permission;
      }
    }
    return mask;
  }

  private static <T> T pick(final Random random, final List<T> from) {
    return from.get(random.nextInt(from.size()));
  }

  @Test
  void theClientAgreesWithTheProgram() {
    final var protocols = Map.of(
        MINT_PROGRAM, List.of(Protocol.MINT),
        PROTOCOL_PROGRAM, List.of(Protocol.JUPITER_SWAP, Protocol.STAKE),
        KAMINO_PROGRAM, List.of(Protocol.KAMINO_LENDING, Protocol.KAMINO_VAULTS)
    );
    final var programs = List.of(MINT_PROGRAM, PROTOCOL_PROGRAM, KAMINO_PROGRAM);
    final var signers = List.of(DELEGATE, FEE_PAYER, OWNER, VAULT);
    final var expiries = List.of(0L, 0L, NOW + 1, Long.MAX_VALUE, NOW, NOW - 1, -5L);
    final var random = new Random(25_28L);
    int accepted = 0;
    int refused = 0;
    for (int i = 0; i < 500; ++i) {
      final var delegateAcls = new DelegateAcl[random.nextInt(7)];
      for (int d = 0; d < delegateAcls.length; ++d) {
        final var grants = new IntegrationPermissions[random.nextInt(6)];
        for (int g = 0; g < grants.length; ++g) {
          final var program = pick(random, programs);
          final var family = protocols.get(program);
          grants[g] = grant(
              // now and then a program or a protocol the SDK does not know
              random.nextInt(8) == 0 ? PublicKey.NONE : program,
              random.nextInt(8) == 0 ? 1 << 15 : pick(random, family).protocolBitFlag(), randomMask(random),
              pick(random, family).protocolBitFlag(), randomMask(random)
          );
        }
        // OWNER can be listed too, VAULT never is
        delegateAcls[d] = delegateAcl(signers.get(random.nextInt(3)), pick(random, expiries), grants);
      }
      final var state = stateAccount(0, new IntegrationAcl[0], delegateAcls, notifyAndSettle(NoticePeriodType.Soft, TimeUnit.Second));
      final var client = createClient(state);

      for (int q = 0; q < 8; ++q) {
        final var required = HashMap.<PublicKey, ProtocolPermissions>newHashMap(2);
        for (int r = random.nextInt(3); r > 0; --r) {
          final var program = pick(random, programs);
          required.put(program, new ProtocolPermissions(pick(random, protocols.get(program)), randomMask(random)));
        }
        for (final var signer : signers) {
          boolean expected = programAcceptsSigner(state, signer, NOW);
          for (final var requirement : required.entrySet()) {
            final var permissions = requirement.getValue();
            for (final long permission : PERMISSIONS) {
              if ((permissions.permissionMask() & permission) != 0) {
                expected &= programAcceptsPermission(
                    state, signer, requirement.getKey(), permissions.protocol().protocolBitFlag(), permission, NOW
                );
              }
            }
          }
          assertEquals(
              expected, client.hasPermissions(signer, required, CLOCK),
              () -> signer + " asks for " + required + " of " + Arrays.deepToString(delegateAcls)
          );
          if (signer.equals(DELEGATE) && !required.isEmpty()) {
            if (expected) {
              ++accepted;
            } else {
              ++refused;
            }
          }
        }
      }
    }
    // the delegate is asked about often enough on both sides
    assertTrue(accepted > 200 && refused > 200, accepted + " accepted, " + refused + " refused");
  }

  @Test
  void anIntegrationListedTwiceEnablesWhatEitherEntryDoes() {
    final var client = createClient(stateAccount(
        0,
        new IntegrationAcl[]{
            acl(KAMINO_PROGRAM, Protocol.KAMINO_LENDING.protocolBitFlag()),
            acl(KAMINO_PROGRAM, Protocol.KAMINO_VAULTS.protocolBitFlag())
        },
        new DelegateAcl[]{delegateAcl(DELEGATE, grant(KAMINO_PROGRAM, Protocol.KAMINO_LENDING.protocolBitFlag(), 8L))},
        notifyAndSettle(NoticePeriodType.Soft, TimeUnit.Second)
    ));
    assertTrue(client.kaminoLendEnabled());
    assertTrue(client.kaminoVaultsEnabled());
    assertFalse(client.integrationEnabled(KAMINO_PROGRAM, Protocol.KAMINO_FARMS.protocolBitFlag()));
    assertGranted(client, KAMINO_PROGRAM, Protocol.KAMINO_LENDING, 8L);
  }

  @Test
  void createStateAccountClientFromAccountInfo() {
    final var state = defaultState();
    final var accountInfo = new AccountInfo<>(
        STATE_KEY,
        new Context(123L, null),
        false,
        0,
        PROTOCOL_PROGRAM,
        BigInteger.ZERO,
        0,
        state.write()
    );
    final var accountClient = GlamAccountClient.createClient(FEE_PAYER, STATE_KEY);
    final var client = accountClient.createStateAccountClient(accountInfo);
    assertEquals("Test Vault", client.name());
    assertSame(accountClient, client.accountClient());
    assertTrue(client.kaminoLendEnabled());
  }
}
