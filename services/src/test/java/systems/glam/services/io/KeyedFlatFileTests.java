package systems.glam.services.io;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.sava.idl.clients.core.gen.SerDe;
import systems.glam.services.tests.LogCapture;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Level;
import java.util.stream.IntStream;

import static java.nio.file.StandardOpenOption.*;
import static org.junit.jupiter.api.Assertions.*;

final class KeyedFlatFileTests {

  private static final int KEY_LEN = 4;
  private static final int ENTRY_SIZE = 8;

  /// 4-byte key + 4-byte value
  private record Entry(int key, int value) implements SerDe {

    static byte[] keyBytes(final int key) {
      final byte[] bytes = new byte[KEY_LEN];
      bytes[0] = (byte) key;
      bytes[1] = (byte) (key >> 8);
      bytes[2] = (byte) (key >> 16);
      bytes[3] = (byte) (key >> 24);
      return bytes;
    }

    @Override
    public int l() {
      return ENTRY_SIZE;
    }

    @Override
    public int write(final byte[] data, final int offset) {
      System.arraycopy(keyBytes(key), 0, data, offset, KEY_LEN);
      System.arraycopy(keyBytes(value), 0, data, offset + KEY_LEN, KEY_LEN);
      return ENTRY_SIZE;
    }
  }

  private static Entry readEntry(final byte[] fileData, final int index) {
    final int offset = index * ENTRY_SIZE;
    return new Entry(readInt(fileData, offset), readInt(fileData, offset + KEY_LEN));
  }

  private static int readInt(final byte[] data, final int offset) {
    return (data[offset] & 0xFF)
        | (data[offset + 1] & 0xFF) << 8
        | (data[offset + 2] & 0xFF) << 16
        | (data[offset + 3] & 0xFF) << 24;
  }

  private static KeyedFlatFile<Entry> createFile(final Path tempDir) {
    return KeyedFlatFile.createFlatFile(ENTRY_SIZE, tempDir.resolve("sub").resolve("entries.dat"));
  }

  /// Every entry point takes the lock in a try/finally. A leaked lock blocks
  /// every other caller and no result assertion can see it, so each test that
  /// mutates the file checks the lock was handed back.
  private static void assertUnlocked(final KeyedFlatFile<Entry> file) {
    assertFalse(((KeyedFlatFileImpl<Entry>) file).lock.isLocked());
  }

  @Test
  void appendPersistsEntriesInOrder(@TempDir final Path tempDir) throws Exception {
    try (final var file = createFile(tempDir)) {
      file.appendEntry(new Entry(1, 11));
      file.appendEntry(new Entry(2, 22));

      final byte[] data = Files.readAllBytes(file.filePath());
      assertEquals(2 * ENTRY_SIZE, data.length);
      assertEquals(new Entry(1, 11), readEntry(data, 0));
      assertEquals(new Entry(2, 22), readEntry(data, 1));
      assertUnlocked(file);
    }
  }

  @Test
  void deleteEntrySwapsLastIntoPlace(@TempDir final Path tempDir) throws Exception {
    try (final var file = createFile(tempDir)) {
      file.appendEntry(new Entry(1, 11));
      file.appendEntry(new Entry(2, 22));
      file.appendEntry(new Entry(3, 33));

      assertEquals(1, file.deleteEntry(Entry.keyBytes(1), null));

      final byte[] data = Files.readAllBytes(file.filePath());
      assertEquals(2 * ENTRY_SIZE, data.length);
      // the last entry moved into the deleted slot; order is not preserved
      assertEquals(new Entry(3, 33), readEntry(data, 0));
      assertEquals(new Entry(2, 22), readEntry(data, 1));
      assertUnlocked(file);
    }
  }

  @Test
  void deleteLastEntryTruncatesWithoutSwap(@TempDir final Path tempDir) throws Exception {
    try (final var file = createFile(tempDir)) {
      file.appendEntry(new Entry(1, 11));
      file.appendEntry(new Entry(2, 22));

      assertEquals(1, file.deleteEntry(Entry.keyBytes(2), null));

      final byte[] data = Files.readAllBytes(file.filePath());
      assertEquals(ENTRY_SIZE, data.length);
      assertEquals(new Entry(1, 11), readEntry(data, 0));
    }
  }

  @Test
  void deleteEntryOnEmptyFileAndMissingKey(@TempDir final Path tempDir) throws Exception {
    try (final var file = createFile(tempDir)) {
      assertEquals(0, file.deleteEntry(Entry.keyBytes(1), null));
      file.appendEntry(new Entry(1, 11));
      assertEquals(0, file.deleteEntry(Entry.keyBytes(9), null));
      assertEquals(ENTRY_SIZE, Files.readAllBytes(file.filePath()).length);
    }
  }

  @Test
  void deleteEntryRemovesEveryMatch(@TempDir final Path tempDir) throws Exception {
    try (final var file = createFile(tempDir)) {
      // duplicate key at the head AND the tail: the tail duplicate is swapped
      // into the deleted slot and must be re-examined, not skipped
      file.appendEntry(new Entry(1, 11));
      file.appendEntry(new Entry(2, 22));
      file.appendEntry(new Entry(1, 33));

      assertEquals(2, file.deleteEntry(Entry.keyBytes(1), null));

      final byte[] data = Files.readAllBytes(file.filePath());
      assertEquals(ENTRY_SIZE, data.length);
      assertEquals(new Entry(2, 22), readEntry(data, 0));
    }
  }

  @Test
  void deleteEntryRemovesConsecutiveMatches(@TempDir final Path tempDir) throws Exception {
    try (final var file = createFile(tempDir)) {
      file.appendEntry(new Entry(1, 11));
      file.appendEntry(new Entry(1, 22));
      file.appendEntry(new Entry(1, 33));

      assertEquals(3, file.deleteEntry(Entry.keyBytes(1), null));
      assertEquals(0, Files.readAllBytes(file.filePath()).length);
    }
  }

  @Test
  void writeEntriesReplacesFileContents(@TempDir final Path tempDir) throws Exception {
    try (final var file = createFile(tempDir)) {
      file.appendEntry(new Entry(9, 99));
      file.writeEntries(List.of(new Entry(1, 11), new Entry(2, 22)));

      final byte[] data = Files.readAllBytes(file.filePath());
      assertEquals(2 * ENTRY_SIZE, data.length);
      assertEquals(new Entry(1, 11), readEntry(data, 0));
      assertEquals(new Entry(2, 22), readEntry(data, 1));
      assertUnlocked(file);
    }
  }

  @Test
  void overwriteFileTruncatesTrailingData(@TempDir final Path tempDir) throws Exception {
    try (final var file = createFile(tempDir)) {
      file.appendEntry(new Entry(1, 11));
      file.appendEntry(new Entry(2, 22));

      final byte[] single = new byte[ENTRY_SIZE];
      new Entry(7, 77).write(single, 0);
      file.overwriteFile(single);

      final byte[] data = Files.readAllBytes(file.filePath());
      assertEquals(ENTRY_SIZE, data.length);
      assertEquals(new Entry(7, 77), readEntry(data, 0));
      assertUnlocked(file);
    }
  }

  /// A real file whose writes can stop short, as a file channel's may, or fail, as on a full disk.
  private static final class FaultyChannel extends FileChannel {

    private final FileChannel file;
    int maxBytesPerWrite = Integer.MAX_VALUE;
    int writesBeforeFailure = Integer.MAX_VALUE;
    /// The write after this many takes no bytes; the ones after it work again.
    int writesBeforeStall = Integer.MAX_VALUE;
    /// Runs once, after the next write that takes bytes.
    Runnable afterWrite;
    boolean failForce;
    boolean failTruncate;

    FaultyChannel(final Path filePath) throws IOException {
      this.file = FileChannel.open(filePath, CREATE, READ, WRITE);
    }

    @Override
    public int write(final ByteBuffer src) throws IOException {
      if (writesBeforeFailure-- == 0) {
        throw new IOException("No space left on device");
      }
      if (writesBeforeStall-- == 0) {
        return 0;
      }
      final int length = Math.min(src.remaining(), maxBytesPerWrite);
      final int written = file.write(src.slice(src.position(), length));
      src.position(src.position() + written);
      final var afterWrite = this.afterWrite;
      if (afterWrite != null) {
        this.afterWrite = null;
        afterWrite.run();
      }
      return written;
    }

    @Override
    public long position() throws IOException {
      return file.position();
    }

    @Override
    public FileChannel position(final long newPosition) throws IOException {
      file.position(newPosition);
      return this;
    }

    @Override
    public long size() throws IOException {
      return file.size();
    }

    @Override
    public FileChannel truncate(final long size) throws IOException {
      if (failTruncate) {
        throw new IOException("truncate failed");
      }
      file.truncate(size);
      return this;
    }

    @Override
    public void force(final boolean metaData) throws IOException {
      if (failForce) {
        throw new IOException("flush failed");
      }
      file.force(metaData);
    }

    @Override
    protected void implCloseChannel() throws IOException {
      file.close();
    }

    @Override
    public int read(final ByteBuffer dst) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long read(final ByteBuffer[] dsts, final int offset, final int length) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int read(final ByteBuffer dst, final long position) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long write(final ByteBuffer[] srcs, final int offset, final int length) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int write(final ByteBuffer src, final long position) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long transferTo(final long position, final long count, final WritableByteChannel target) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long transferFrom(final ReadableByteChannel src, final long position, final long count) {
      throw new UnsupportedOperationException();
    }

    @Override
    public MappedByteBuffer map(final MapMode mode, final long position, final long size) throws IOException {
      return file.map(mode, position, size);
    }

    @Override
    public FileLock lock(final long position, final long size, final boolean shared) {
      throw new UnsupportedOperationException();
    }

    @Override
    public FileLock tryLock(final long position, final long size, final boolean shared) {
      throw new UnsupportedOperationException();
    }
  }

  private static List<Entry> readEntries(final Path filePath) throws IOException {
    final byte[] data = Files.readAllBytes(filePath);
    assertEquals(0, data.length % ENTRY_SIZE, () -> data.length + " bytes are not whole entries");
    return IntStream.range(0, data.length / ENTRY_SIZE).mapToObj(i -> readEntry(data, i)).toList();
  }

  @Test
  void aWriteThatStopsShortIsCompleted(@TempDir final Path tempDir) throws Exception {
    final var filePath = tempDir.resolve("entries.dat");
    final var channel = new FaultyChannel(filePath);
    channel.maxBytesPerWrite = 3;
    try (final var file = new KeyedFlatFileImpl<Entry>(ENTRY_SIZE, filePath, channel)) {
      file.appendEntry(new Entry(1, 11));
      file.appendEntry(new Entry(2, 22));
      assertEquals(List.of(new Entry(1, 11), new Entry(2, 22)), readEntries(filePath));

      file.writeEntries(List.of(new Entry(3, 33), new Entry(4, 44), new Entry(5, 55)));
      assertEquals(List.of(new Entry(3, 33), new Entry(4, 44), new Entry(5, 55)), readEntries(filePath));
    }
  }

  @Test
  void anAppendKeepsWhatAnotherHandleAppendedMeanwhile(@TempDir final Path tempDir) throws Exception {
    final var filePath = tempDir.resolve("entries.dat");
    final var channel = new FaultyChannel(filePath);
    try (final var file = new KeyedFlatFileImpl<Entry>(ENTRY_SIZE, filePath, channel);
         final var other = KeyedFlatFile.<Entry>createFlatFile(ENTRY_SIZE, filePath)) {
      channel.afterWrite = () -> other.appendEntry(new Entry(2, 22));
      file.appendEntry(new Entry(1, 11));
    }
    assertEquals(List.of(new Entry(1, 11), new Entry(2, 22)), readEntries(filePath));
  }

  @Test
  void aFailedAppendLeavesTheEntriesBeforeIt(@TempDir final Path tempDir) throws Exception {
    final var filePath = tempDir.resolve("entries.dat");
    final var channel = new FaultyChannel(filePath);
    try (final var file = new KeyedFlatFileImpl<Entry>(ENTRY_SIZE, filePath, channel)) {
      file.appendEntry(new Entry(1, 11));

      // part of the entry reaches the file, then the disk is full
      channel.maxBytesPerWrite = 3;
      channel.writesBeforeFailure = 1;
      final var full = assertThrows(UncheckedIOException.class, () -> file.appendEntry(new Entry(2, 22)));
      assertEquals("No space left on device", full.getCause().getMessage());
      assertEquals(List.of(new Entry(1, 11)), readEntries(filePath));
      assertUnlocked(file);

      // the whole entry reaches the file, but not the device
      channel.writesBeforeFailure = Integer.MAX_VALUE;
      channel.failForce = true;
      final var unflushed = assertThrows(UncheckedIOException.class, () -> file.appendEntry(new Entry(3, 33)));
      assertEquals("flush failed", unflushed.getCause().getMessage());
      assertEquals(List.of(new Entry(1, 11)), readEntries(filePath));

      channel.failForce = false;
      file.appendEntry(new Entry(4, 44));
      assertEquals(List.of(new Entry(1, 11), new Entry(4, 44)), readEntries(filePath));
    }
  }

  @Test
  void aWriteThatStallsIsTakenBack(@TempDir final Path tempDir) throws Exception {
    final var filePath = tempDir.resolve("entries.dat");
    final var channel = new FaultyChannel(filePath);
    try (final var file = new KeyedFlatFileImpl<Entry>(ENTRY_SIZE, filePath, channel)) {
      file.appendEntry(new Entry(1, 11));

      channel.maxBytesPerWrite = 3;
      channel.writesBeforeStall = 1;
      assertThrows(UncheckedIOException.class, () -> file.appendEntry(new Entry(2, 22)));
      assertEquals(List.of(new Entry(1, 11)), readEntries(filePath));
      assertUnlocked(file);
    }
  }

  @Test
  void anOverwriteThatWritesNothingLeavesTheEntries(@TempDir final Path tempDir) throws Exception {
    final var filePath = tempDir.resolve("entries.dat");
    final var channel = new FaultyChannel(filePath);
    try (final var file = new KeyedFlatFileImpl<Entry>(ENTRY_SIZE, filePath, channel)) {
      file.appendEntry(new Entry(1, 11));
      file.appendEntry(new Entry(2, 22));

      channel.writesBeforeStall = 0;
      assertThrows(UncheckedIOException.class, () -> file.writeEntries(List.of(new Entry(3, 33))));
      assertEquals(List.of(new Entry(1, 11), new Entry(2, 22)), readEntries(filePath));

      channel.writesBeforeFailure = 0;
      assertThrows(UncheckedIOException.class, () -> file.writeEntries(List.of(new Entry(3, 33))));
      assertEquals(List.of(new Entry(1, 11), new Entry(2, 22)), readEntries(filePath));
      assertUnlocked(file);

      // part of an entry that an earlier write could not take back is still removed
      channel.maxBytesPerWrite = 3;
      channel.writesBeforeFailure = 1;
      channel.failTruncate = true;
      assertThrows(UncheckedIOException.class, () -> file.appendEntry(new Entry(4, 44)));
      assertEquals((2 * ENTRY_SIZE) + 3, Files.size(filePath));
      channel.writesBeforeFailure = 0;
      channel.failTruncate = false;
      assertThrows(UncheckedIOException.class, () -> file.writeEntries(List.of(new Entry(3, 33))));
      assertEquals(List.of(new Entry(1, 11), new Entry(2, 22)), readEntries(filePath));
    }
  }

  @Test
  void aDeleteThatCannotBeFlushedIsReported(@TempDir final Path tempDir) throws Exception {
    final var filePath = tempDir.resolve("entries.dat");
    final var channel = new FaultyChannel(filePath);
    try (final var file = new KeyedFlatFileImpl<Entry>(ENTRY_SIZE, filePath, channel)) {
      file.appendEntry(new Entry(1, 11));

      channel.failForce = true;
      final var unflushed = assertThrows(UncheckedIOException.class, () -> file.deleteEntry(Entry.keyBytes(1), null));
      assertEquals("flush failed", unflushed.getCause().getMessage());
      assertUnlocked(file);
    }
  }

  @Test
  void aFailedOverwriteLeavesTheFileEmpty(@TempDir final Path tempDir) throws Exception {
    final var filePath = tempDir.resolve("entries.dat");
    final var channel = new FaultyChannel(filePath);
    try (final var file = new KeyedFlatFileImpl<Entry>(ENTRY_SIZE, filePath, channel)) {
      file.appendEntry(new Entry(1, 11));
      file.appendEntry(new Entry(2, 22));

      // neither the old entries nor the new ones are whole any more
      channel.maxBytesPerWrite = 3;
      channel.writesBeforeFailure = 1;
      assertThrows(UncheckedIOException.class, () -> file.writeEntries(List.of(new Entry(3, 33), new Entry(4, 44))));
      assertEquals(List.of(), readEntries(filePath));
      assertUnlocked(file);
    }
  }

  @Test
  void aFailedWriteThatCannotBeTakenBackReportsBothFailures(@TempDir final Path tempDir) throws Exception {
    final var filePath = tempDir.resolve("entries.dat");
    final var channel = new FaultyChannel(filePath);
    channel.writesBeforeFailure = 0;
    channel.failTruncate = true;
    try (final var file = new KeyedFlatFileImpl<Entry>(ENTRY_SIZE, filePath, channel)) {
      final var failure = assertThrows(UncheckedIOException.class, () -> file.appendEntry(new Entry(1, 11))).getCause();
      assertEquals("No space left on device", failure.getMessage());
      assertEquals(1, failure.getSuppressed().length);
      assertEquals("truncate failed", failure.getSuppressed()[0].getMessage());
      assertUnlocked(file);
    }
  }

  @Test
  void anAppendReplacesWhatAFailedWriteCouldNotTakeBack(@TempDir final Path tempDir) throws Exception {
    final var filePath = tempDir.resolve("entries.dat");
    final var channel = new FaultyChannel(filePath);
    try (final var file = new KeyedFlatFileImpl<Entry>(ENTRY_SIZE, filePath, channel)) {
      file.appendEntry(new Entry(1, 11));

      channel.maxBytesPerWrite = 3;
      channel.writesBeforeFailure = 1;
      channel.failTruncate = true;
      assertThrows(UncheckedIOException.class, () -> file.appendEntry(new Entry(2, 22)));
      assertEquals(ENTRY_SIZE + 3, Files.size(filePath));

      channel.maxBytesPerWrite = Integer.MAX_VALUE;
      channel.writesBeforeFailure = Integer.MAX_VALUE;
      channel.failTruncate = false;
      file.appendEntry(new Entry(3, 33));
    }
    assertEquals(List.of(new Entry(1, 11), new Entry(3, 33)), readEntries(filePath));
  }

  @Test
  void aDeleteIgnoresWhatAFailedWriteCouldNotTakeBack(@TempDir final Path tempDir) throws Exception {
    // the leftover ends within the key, then after it
    for (final int leftover : new int[]{3, 5}) {
      final var filePath = tempDir.resolve(leftover + ".dat");
      final var channel = new FaultyChannel(filePath);
      try (final var file = new KeyedFlatFileImpl<Entry>(ENTRY_SIZE, filePath, channel)) {
        file.appendEntry(new Entry(1, 11));
        file.appendEntry(new Entry(2, 22));

        channel.maxBytesPerWrite = leftover;
        channel.writesBeforeFailure = 1;
        channel.failTruncate = true;
        assertThrows(UncheckedIOException.class, () -> file.appendEntry(new Entry(3, 33)));
        assertEquals((2 * ENTRY_SIZE) + leftover, Files.size(filePath));
        channel.maxBytesPerWrite = Integer.MAX_VALUE;
        channel.writesBeforeFailure = Integer.MAX_VALUE;
        channel.failTruncate = false;

        assertEquals(0, file.deleteEntry(Entry.keyBytes(3), null));
        assertEquals(1, file.deleteEntry(Entry.keyBytes(1), null));
        assertEquals(List.of(new Entry(2, 22)), readEntries(filePath));
      }
    }
  }

  @Test
  void readEntriesEmptiesAFileWithPartOfAnEntryAndSaysSo(@TempDir final Path tempDir) throws Exception {
    final var filePath = tempDir.resolve("entries.dat");
    final byte[] entries = new byte[2 * ENTRY_SIZE];
    new Entry(1, 11).write(entries, 0);
    new Entry(2, 22).write(entries, ENTRY_SIZE);
    try (final var log = LogCapture.attach(KeyedFlatFile.class.getName())) {
      Files.write(filePath, entries);
      assertArrayEquals(entries, KeyedFlatFile.readEntries(ENTRY_SIZE, filePath));
      assertArrayEquals(entries, Files.readAllBytes(filePath));
      assertEquals(List.of(), log.messages());

      Files.write(filePath, new byte[]{3, 0, 0}, APPEND);
      assertArrayEquals(new byte[0], KeyedFlatFile.readEntries(ENTRY_SIZE, filePath));
      assertEquals(0, Files.size(filePath));
      log.assertLogged(Level.WARNING, filePath.toString());
    }
  }

  @Test
  void closeIsIdempotent(@TempDir final Path tempDir) {
    final var file = createFile(tempDir);
    file.close();
    assertUnlocked(file);
    assertDoesNotThrow(file::close);
    assertUnlocked(file);
  }

  @Test
  void appendingToAReopenedFileSeeksToTheEnd(@TempDir final Path tempDir) throws Exception {
    // a cache file outlives the process: a fresh channel starts at position 0,
    // so appending without seeking to the end overwrites the first entry
    final var filePath = tempDir.resolve("sub").resolve("entries.dat");
    try (final var file = KeyedFlatFile.<Entry>createFlatFile(ENTRY_SIZE, filePath)) {
      file.appendEntry(new Entry(1, 11));
      file.appendEntry(new Entry(2, 22));
    }

    try (final var reopened = KeyedFlatFile.<Entry>createFlatFile(ENTRY_SIZE, filePath)) {
      reopened.appendEntry(new Entry(3, 33));
    }

    final byte[] data = Files.readAllBytes(filePath);
    assertEquals(3 * ENTRY_SIZE, data.length);
    assertEquals(new Entry(1, 11), readEntry(data, 0));
    assertEquals(new Entry(2, 22), readEntry(data, 1));
    assertEquals(new Entry(3, 33), readEntry(data, 2));
  }
}
