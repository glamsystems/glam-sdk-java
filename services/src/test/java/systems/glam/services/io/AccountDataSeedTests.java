package systems.glam.services.io;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.sava.core.accounts.PublicKey;
import software.sava.idl.clients.kamino.scope.gen.types.OracleMappings;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static software.sava.core.accounts.PublicKey.fromBase58Encoded;

/// Each seed of the `accountData` fuzz target holds the shape it is named for. The
/// decompression-bomb seed is held by `FileUtilsTests.aDecompressionBombIsRejectedNotInflated`.
final class AccountDataSeedTests {

  private static final PublicKey KEY = fromBase58Encoded("3H7XbyVaYusyzQCncfRSBx3zgvfmjGG7wrr3ARtXF1o7");

  static byte[] seed(final String name) {
    try (final var in = AccountDataSeedTests.class.getResourceAsStream("/fuzz/accountData/" + name)) {
      return Objects.requireNonNull(in, name).readAllBytes();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Path compressedFile(final Path dir, final byte[] bytes) throws IOException {
    final var path = FileUtils.resolveCompressedAccountPath(dir, KEY);
    Files.write(path, bytes);
    return path;
  }

  /// The account the seed decodes to is the mainnet snapshot it was taken as, held by its digest
  /// as the state-account seed is held to the unit tests' fixture: no other copy of it is kept.
  @Test
  void theMainnetMappingsSeedDecodesToTheSnapshotsScopeOracleMappings(@TempDir final Path dir)
      throws IOException, NoSuchAlgorithmException {
    final var read = FileUtils.readAccountData(compressedFile(dir, seed("mainnet-mappings.gz")));
    assertTrue(read.isAccount());
    assertEquals(OracleMappings.BYTES, read.data().length);
    assertTrue(OracleMappings.DISCRIMINATOR.equals(read.data(), 0));
    assertEquals(
        "b1698bddc139bb5a55c94cbc444375196f415d183fc7e207391260833c413ff2",
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(read.data()))
    );
  }

  @Test
  void theGzipMagicOnlySeedIsRefusedAndDeleted(@TempDir final Path dir) throws IOException {
    final byte[] seed = seed("gzip-magic-only");
    assertArrayEquals(new byte[]{0x1f, (byte) 0x8b}, seed);

    final var path = compressedFile(dir, seed);
    assertSame(AccountData.EMPTY, FileUtils.readAccountData(path));
    assertFalse(Files.exists(path));
  }

  @Test
  void theEmptySeedIsRefusedAndDeleted(@TempDir final Path dir) throws IOException {
    final byte[] seed = seed("empty");
    assertEquals(0, seed.length);

    final var path = compressedFile(dir, seed);
    assertSame(AccountData.EMPTY, FileUtils.readAccountData(path));
    assertFalse(Files.exists(path));
  }
}
