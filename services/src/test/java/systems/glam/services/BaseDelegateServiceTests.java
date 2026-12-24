package systems.glam.services;

import org.junit.jupiter.api.Test;
import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.SolanaAccounts;
import software.sava.rpc.json.http.response.AccountInfo;
import software.sava.rpc.json.http.response.Context;
import systems.glam.sdk.GlamAccountClient;
import systems.glam.sdk.GlamAccounts;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.AccountType;
import systems.glam.services.tests.ResourceUtil;

import java.io.IOException;
import java.math.BigInteger;
import java.util.Map;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static software.sava.core.accounts.PublicKey.fromBase58Encoded;

final class BaseDelegateServiceTests {

  private static final PublicKey FEE_PAYER = fromBase58Encoded("F1oQY1jbdiJyxxeeuMBF2NsUckboyWo6TSXNqzJbrhxs");
  private static final PublicKey STATE_KEY = fromBase58Encoded("3H7XbyVaYusyzQCncfRSBx3zgvfmjGG7wrr3ARtXF1o7");
  /// The vault the mainnet state account at [#STATE_KEY] names as its own.
  private static final PublicKey VAULT_KEY = fromBase58Encoded("78QKcBznba5j7Cj3rBJ1JhXSdc71K3KpmxhoDneZRakS");

  private static GlamAccountClient createClient() {
    return GlamAccountClient.createClient(SolanaAccounts.MAIN_NET, GlamAccounts.MAIN_NET, FEE_PAYER, STATE_KEY);
  }

  private static BaseDelegateService createService(final GlamAccountClient client) {
    return new BaseDelegateService(client) {
    };
  }

  private static AccountInfo<byte[]> account(final PublicKey key, final byte[] data) {
    return new AccountInfo<>(
        key, new Context(1L, null), false, 0, GlamAccounts.MAIN_NET.protocolProgram(), BigInteger.ZERO, 0, data
    );
  }

  @Test
  void theClientIsTheOneTheServiceWasBuiltWith() {
    final var client = createClient();
    assertSame(client, createService(client).glamAccountClient());
  }

  @Test
  void theKeyIsTheClientsStateKey() {
    assertEquals(STATE_KEY, createService(createClient()).key());
  }

  @Test
  void theVaultKeyIsTheVaultOfTheClientsState() {
    assertEquals(VAULT_KEY, createService(createClient()).vaultKey());
  }

  @Test
  void theStateAccountIsReadFromTheServicesOwnKey() throws IOException {
    final byte[] data = ResourceUtil.readResource("accounts/glam/min_state/" + STATE_KEY + ".dat.gz");
    final var service = createService(createClient());

    final var stateAccount = service.stateAccount(Map.of(
        FEE_PAYER, account(FEE_PAYER, data),
        STATE_KEY, account(STATE_KEY, data)
    ));
    assertEquals(STATE_KEY, stateAccount._address());
    assertEquals("GLAM SOL", new String(stateAccount.name(), US_ASCII).trim());
    assertEquals(AccountType.TokenizedVault, stateAccount.accountType());
    assertEquals(fromBase58Encoded("So11111111111111111111111111111111111111112"), stateAccount.baseAssetMint());
    assertEquals(VAULT_KEY, stateAccount.vault());
  }
}
