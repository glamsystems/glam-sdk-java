package systems.glam.services.io;

import software.sava.idl.clients.core.gen.SerDe;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.locks.ReentrantLock;

import static java.lang.System.Logger.Level.WARNING;

final class KeyedFlatFileImpl<E extends SerDe> implements KeyedFlatFile<E> {

  private static final System.Logger logger = System.getLogger(KeyedFlatFile.class.getName());

  private final int entrySize;
  /// Package-private so tests can assert the lock is released; a leaked lock
  /// blocks every other caller and no result assertion can see it.
  final ReentrantLock lock;
  private final Path filePath;
  private final FileChannel fileChannel;

  KeyedFlatFileImpl(final int entrySize, final Path filePath, final FileChannel fileChannel) {
    this.entrySize = entrySize;
    this.filePath = filePath;
    this.lock = new ReentrantLock();
    this.fileChannel = fileChannel;
  }

  static byte[] readEntries(final int entrySize, final Path filePath) throws IOException {
    final byte[] data = Files.readAllBytes(filePath);
    if (data.length % entrySize == 0) {
      return data;
    }
    logger.log(WARNING, "Emptying {0}, which holds part of an entry.", filePath);
    final byte[] none = new byte[0];
    Files.write(filePath, none);
    return none;
  }

  @Override
  public Path filePath() {
    return filePath;
  }

  @Override
  public void appendEntry(final E entry) {
    final byte[] data = new byte[this.entrySize];
    entry.write(data, 0);
    lock.lock();
    try {
      write(data, entriesSize(), false);
    } catch (final IOException ex) {
      throw new UncheckedIOException(ex);
    } finally {
      lock.unlock();
    }
  }

  /// The size of the whole entries, without part of one that a failed write could not take back.
  private long entriesSize() throws IOException {
    final long size = fileChannel.size();
    return size - (size % entrySize);
  }

  /// A write that fails ends the file at `offset`: part of an entry left behind would misalign every
  /// entry appended after it. One that fails before its first byte leaves the entries as they were.
  /// An append does not end the file at its entry, because another handle may have appended since.
  private void write(final byte[] data, final long offset, final boolean endFile) throws IOException {
    final var buffer = ByteBuffer.wrap(data);
    try {
      fileChannel.position(offset);
      while (buffer.hasRemaining()) {
        if (fileChannel.write(buffer) == 0) {
          throw new IOException("No bytes written to " + filePath);
        }
      }
      if (endFile) {
        fileChannel.truncate(fileChannel.position());
      }
      fileChannel.force(false);
    } catch (final IOException ex) {
      try {
        fileChannel.truncate(buffer.position() == 0 ? entriesSize() : offset);
      } catch (final IOException truncateFailure) {
        ex.addSuppressed(truncateFailure);
      }
      throw ex;
    }
  }

  @Override
  public int deleteEntry(final byte[] key, final E removed) {
    lock.lock();
    try {
      long fileSize = entriesSize();
      if (fileSize == 0) {
        return 0;
      }

      final var mappedBuffer = fileChannel.map(FileChannel.MapMode.READ_WRITE, 0, fileSize);

      int numRemoved = 0;
      final byte[] keyBytes = new byte[key.length];
      long lastElementOffset = fileSize - entrySize;
      for (int i = 0; i < fileSize; i += entrySize) {
        mappedBuffer.position(i);
        mappedBuffer.get(keyBytes);
        if (Arrays.equals(key, keyBytes)) {
          if (i < lastElementOffset) {
            final byte[] lastEntry = new byte[entrySize];
            mappedBuffer.position(Math.toIntExact(lastElementOffset));
            mappedBuffer.get(lastEntry);
            mappedBuffer.position(i);
            mappedBuffer.put(lastEntry);
            mappedBuffer.force();
            // the swapped-in last entry may match too; re-examine this slot
            i -= entrySize;
          }

          fileChannel.truncate(lastElementOffset);
          fileChannel.force(false);
          fileSize = lastElementOffset;
          lastElementOffset = fileSize - entrySize;
          ++numRemoved;
        }
      }

      return numRemoved;
    } catch (final IOException ex) {
      throw new UncheckedIOException(ex);
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void writeEntries(final Collection<E> entries) {
    final byte[] data = new byte[entries.size() * this.entrySize];
    int offset = 0;
    for (final E entry : entries) {
      entry.write(data, offset);
      offset += this.entrySize;
    }
    overwriteFile(data);
  }

  @Override
  public void overwriteFile(final byte[] data) {
    lock.lock();
    try {
      write(data, 0, true);
    } catch (final IOException ex) {
      throw new UncheckedIOException(ex);
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void close() {
    lock.lock();
    try {
      if (fileChannel.isOpen()) {
        fileChannel.close();
      }
    } catch (final IOException ex) {
      throw new UncheckedIOException(ex);
    } finally {
      lock.unlock();
    }
  }
}
