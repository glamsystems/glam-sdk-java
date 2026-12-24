package systems.glam.services.io;

import software.sava.idl.clients.core.gen.SerDe;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;

public interface KeyedFlatFile<E extends SerDe> extends AutoCloseable {

  static <E extends SerDe> KeyedFlatFile<E> createFlatFile(final int entrySize, final Path filePath) {
    try {
      Files.createDirectories(filePath.getParent());
      final var fileChannel = FileChannel.open(
          filePath,
          StandardOpenOption.CREATE,
          StandardOpenOption.READ,
          StandardOpenOption.WRITE
      );
      return new KeyedFlatFileImpl<>(entrySize, filePath, fileChannel);
    } catch (final IOException ex) {
      throw new UncheckedIOException(ex);
    }
  }

  /// The entries of a file. One that holds part of an entry is emptied and answers none: whatever
  /// follows the part is misaligned, and nothing in the file tells where the part is.
  static byte[] readEntries(final int entrySize, final Path filePath) throws IOException {
    return KeyedFlatFileImpl.readEntries(entrySize, filePath);
  }

  Path filePath();

  void appendEntry(final E entry);

  int deleteEntry(final byte[] key, final E removed);

  void writeEntries(final Collection<E> entries);

  void overwriteFile(final byte[] data);

  void close();
}
