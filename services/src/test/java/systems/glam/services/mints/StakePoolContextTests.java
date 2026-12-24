package systems.glam.services.mints;

import org.junit.jupiter.api.Test;
import software.sava.core.accounts.PublicKey;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class StakePoolContextTests {

  private static PublicKey key(final int id) {
    final byte[] bytes = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    bytes[0] = (byte) id;
    return PublicKey.createPubKey(bytes);
  }

  @Test
  void writeReportsTheLengthOfWhatReadTakesBack() {
    final var context = StakePoolContext.createContext(key(1), key(2), key(3));
    final byte[] data = new byte[StakePoolContext.BYTES + 5];
    assertEquals(StakePoolContext.BYTES, context.write(data, 5));
    assertEquals(context, StakePoolContext.read(key(1), data, 5));
  }
}
