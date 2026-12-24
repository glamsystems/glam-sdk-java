package systems.glam.services.execution;

import org.junit.jupiter.api.Test;
import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.meta.AccountMeta;
import software.sava.core.tx.Instruction;
import systems.comodal.jsoniter.JsonIterator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class FormatUtilTests {

  private static PublicKey key(final int id) {
    final byte[] bytes = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    bytes[0] = (byte) id;
    return PublicKey.createPubKey(bytes);
  }

  private static Instruction ix() {
    return Instruction.createInstruction(
        AccountMeta.createInvoked(key(1)),
        List.of(
            AccountMeta.createWritableSigner(key(2)),
            AccountMeta.createRead(key(3)),
            AccountMeta.createWrite(key(4)),
            AccountMeta.createReadOnlySigner(key(5))
        ),
        new byte[]{1, 2, 3}
    );
  }

  @Test
  void formatAccountsEncodesFlags() {
    assertEquals(
        key(2).toBase58() + ":ws\",\""
            + key(3).toBase58() + ":r\",\""
            + key(4).toBase58() + ":w\",\""
            + key(5).toBase58() + ":rs",
        FormatUtil.formatAccounts(ix())
    );
  }

  @Test
  void formatInstructionIsJsonShaped() {
    final var formatted = FormatUtil.formatInstruction(ix());
    assertTrue(formatted.contains("\"p\": \"" + key(1).toBase58() + '"'), formatted);
    assertTrue(formatted.contains("\"d\": \"" + Base64.getEncoder().encodeToString(new byte[]{1, 2, 3}) + '"'), formatted);
  }

  @Test
  void formatInstructionExceptionWrapsTheEventAndInstructions() {
    final var formatted = FormatUtil.formatInstructionException("simFailure", List.of(ix()));
    assertTrue(formatted.contains("\"e\": \"simFailure\""), formatted);
    // the instructions must actually be rendered, not just the envelope
    assertTrue(formatted.contains("\"p\": \"" + key(1).toBase58() + '"'), formatted);
    assertEquals(
        "{\n"
            + "  \"e\": \"simFailure\",\n"
            + "  \"ix\": [\n"
            + "   " + FormatUtil.formatInstruction(ix()) + "\n"
            + "  ]\n"
            + "}\n",
        formatted
    );
  }

  @Test
  void formatLogs() {
    assertEquals("", FormatUtil.formatLogs(List.of()));
    final var formatted = FormatUtil.formatLogs(List.of("log one", "log two"));
    assertEquals("\n    \"log one\",\n    \"log two\"", formatted);
    assertEquals(
        "\n    \"Program log: \\\"a\\\\b\\\"\\n\"",
        FormatUtil.formatLogs(List.of("Program log: \"a\\b\"\n"))
    );
  }

  /// Text a report does not control: a log, an exception's message, an error an RPC node named.
  private static final String RAW_TEXT = "say \"hi\", \\ and\n\ta new line";
  private static final String ESCAPED_TEXT = "say \\\"hi\\\", \\\\ and\\n\\ta new line";

  /// Compares the exact text: the parser below also accepts a raw line break inside a string.
  private static void assertEscaped(final String report, final String name, final String rawText) {
    assertTrue(rawText.contains(RAW_TEXT), rawText);
    final var escaped = '"' + name + "\": \"" + rawText.replace(RAW_TEXT, ESCAPED_TEXT) + '"';
    assertTrue(report.contains(escaped), report);
  }

  private static String field(final String report, final String... path) {
    final var ji = JsonIterator.parse(report);
    for (final var name : path) {
      assertNotNull(ji.skipUntil(name), () -> name + " in " + report);
    }
    return ji.readString();
  }

  private static List<String> logs(final String report) {
    final var logs = new ArrayList<String>();
    for (final var ji = JsonIterator.parse(report).skipUntil("logs"); ji.readArray(); ) {
      logs.add(ji.readString());
    }
    return logs;
  }

  /// The text is escaped wherever a report carries it, and the fields after it still read.
  @Test
  void reportsEscapeTheirText() {
    final var rawLogs = List.of(RAW_TEXT, "Program log: x");

    final var exception = FormatUtil.formatInstructionException(RAW_TEXT, List.of(ix()));
    assertEscaped(exception, "e", RAW_TEXT);
    final var instructions = JsonIterator.parse(exception).skipUntil("ix");
    assertTrue(instructions.readArray());
    assertEquals(key(1).toBase58(), instructions.skipUntil("p").readString());

    final var tx = transaction();
    final var simulated = FormatUtil.formatSimulation(RAW_TEXT, tx, simulation(rawLogs));
    assertEscaped(simulated, "event", RAW_TEXT);
    assertEquals(tx.base64EncodeToString(), field(simulated, "tx"));
    assertEquals(rawLogs, logs(simulated));

    final var ixError = new software.sava.rpc.json.http.response.TransactionError.InstructionError(
        0, new software.sava.rpc.json.http.response.IxError.Unknown(RAW_TEXT));
    final var failedIx = FormatUtil.formatTransactionResult(result(ixError, simulation(rawLogs), RAW_TEXT));
    assertEquals(rawLogs, logs(failedIx));
    assertEscaped(failedIx, "sig", RAW_TEXT);
    assertEquals(tx.base64EncodeToString(), field(failedIx, "tx"));
    assertEquals(key(1).toBase58(), field(failedIx, "failedIx", "programId"));
    assertEscaped(failedIx, "error", ixError.toString());

    final var txError = new software.sava.rpc.json.http.response.TransactionError.Unknown(RAW_TEXT);
    final var failedTx = FormatUtil.formatTransactionResult(result(txError, null, null));
    assertEscaped(failedTx, "error", txError.toString());

    final var succeeded = FormatUtil.formatTransactionResult(result(null, null, RAW_TEXT));
    assertEscaped(succeeded, "sig", RAW_TEXT);
  }

  /// A report describes a failure, so a missing text must not become one.
  @Test
  void aNullTextRendersInsteadOfThrowing() {
    assertEquals("\n    \"a\",\n    \"null\"", FormatUtil.formatLogs(Arrays.asList("a", null)));
    assertEquals("null", field(FormatUtil.formatInstructionException(null, List.of(ix())), "e"));
    assertEquals("null", field(FormatUtil.formatSimulation(null, transaction(), simulation(List.of())), "event"));
  }

  private static software.sava.rpc.json.http.response.TxSimulation simulation(final List<String> logs) {
    return new software.sava.rpc.json.http.response.TxSimulation(
        null, null, java.util.OptionalLong.empty(), 0, logs,
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
        null, java.util.OptionalInt.empty(), null, null
    );
  }

  private static software.sava.core.tx.Transaction transaction() {
    return software.sava.core.tx.Transaction.createTx(key(8), List.of(ix()));
  }

  /// ravina refuses instructions no v1 transaction can encode with a SIZE_LIMIT_EXCEEDED result
  /// that carries no transaction; the report still renders, from the batch itself.
  @Test
  void formatTransactionResultRendersASizeRefusalWithoutATransaction() {
    final var result = new software.sava.services.solana.transactions.TransactionResult(
        List.of(ix(), ix()), true, 1_400_000, 0L, null, 0, null,
        software.sava.services.solana.transactions.TransactionResult.SIZE_LIMIT_EXCEEDED, null, null
    );
    final var formatted = FormatUtil.formatTransactionResult(result);
    assertTrue(formatted.contains("\"numInstructions\": 2"), formatted);
    assertTrue(formatted.contains("\"size\": 0"), formatted);
    assertTrue(formatted.contains("\"tx\": null"), formatted);
    assertTrue(formatted.contains("SIZE_LIMIT_EXCEEDED"), formatted);
  }

  @Test
  void formatInstructionsJoinsWithCommas() {
    final var single = FormatUtil.formatInstruction(ix());
    assertEquals(single + ",\n" + single, FormatUtil.formatInstructions(List.of(ix(), ix())));
  }

  @Test
  void simulationsFormatTheTransactionAndLogs() {
    final var tx = transaction();
    final var formatted = FormatUtil.formatSimulation("simulated", tx, simulation(List.of("Program log: x")));
    assertTrue(formatted.contains("\"event\": \"simulated\""), formatted);
    assertTrue(formatted.contains(tx.base64EncodeToString()), formatted);
    assertTrue(formatted.contains("Program log: x"), formatted);
    assertTrue(formatted.contains(key(1).toBase58()), formatted);
  }

  private static software.sava.services.solana.transactions.TransactionResult result(
      final software.sava.rpc.json.http.response.TransactionError error,
      final software.sava.rpc.json.http.response.TxSimulation simulation,
      final String formattedSig) {
    return new software.sava.services.solana.transactions.TransactionResult(
        List.of(ix()), false, 200_000, 42L,
        transaction(), 123, simulation, error, "sig", formattedSig
    );
  }

  @Test
  void successfulResultsFormatTheFeeAndSig() {
    final var formatted = FormatUtil.formatTransactionResult(result(null, null, "https://solscan.io/tx/abc"));
    assertTrue(formatted.contains("\"cuBudget\": 200000"), formatted);
    assertTrue(formatted.contains("\"cuPrice\": 42"), formatted);
    assertTrue(formatted.contains("\"sig\": \"https://solscan.io/tx/abc\""), formatted);
    assertTrue(formatted.contains("\"numInstructions\": 1"), formatted);
    assertTrue(formatted.contains("\"size\": " + transaction().size()), formatted);
    // the error form carries every field above too: only a failure reports an error or logs
    assertFalse(formatted.contains("\"error\""), formatted);
    assertFalse(formatted.contains("\"logs\""), formatted);

    // a blank signature renders as a JSON null, unquoted; so does an absent one
    final var unsigned = FormatUtil.formatTransactionResult(result(null, null, " "));
    assertTrue(unsigned.contains("\"sig\": null"), unsigned);
    final var absent = FormatUtil.formatTransactionResult(result(null, null, null));
    assertTrue(absent.contains("\"sig\": null"), absent);
    // the whole block is indented one space
    assertTrue(unsigned.startsWith(" "), unsigned);
  }

  /// Solana charges 5,000 lamports per required signature. The transaction needs three and bids no
  /// priority fee, so 15,000 lamports: written in SOL as a plain decimal, no exponent, no trailing zeros.
  @Test
  void theFeeIsAPlainDecimalInSol() {
    assertEquals(3, transaction().numSigners());
    final var succeeded = FormatUtil.formatTransactionResult(result(null, null, null));
    assertTrue(succeeded.contains("\"fee\": 0.000015,"), succeeded);
    final var failed = FormatUtil.formatTransactionResult(
        result(software.sava.services.solana.transactions.TransactionResult.EXPIRED, null, null));
    assertTrue(failed.contains("\"fee\": 0.000015,"), failed);
  }

  @Test
  void aGlamInstructionErrorNamesTheProtocolError() {
    final var error = new software.sava.rpc.json.http.response.TransactionError.InstructionError(
        0, new software.sava.rpc.json.http.response.IxError.Custom(48_000L));
    final var formatted = FormatUtil.formatTransactionResult(
        result(error, simulation(List.of("Program log: failed")), null));
    assertTrue(formatted.contains("\"failedIx\""), formatted);
    assertTrue(formatted.contains("\"index\": 0"), formatted);
    assertTrue(formatted.contains("\"programId\": \"" + key(1).toBase58() + '"'), formatted);
    // 48000 is UnauthorizedSigner in the glam protocol error table
    assertTrue(formatted.contains("\"error\": \"Signer is not authorized\""), formatted);
    assertTrue(formatted.contains("Program log: failed"), formatted);
  }

  @Test
  void unknownErrorsFallBackToTheirToString() {
    // a custom code outside the glam table renders the raw error
    final var unknownCode = new software.sava.rpc.json.http.response.TransactionError.InstructionError(
        0, new software.sava.rpc.json.http.response.IxError.Custom(1L));
    final var custom = FormatUtil.formatTransactionResult(result(unknownCode, null, null));
    // the failed transaction is rendered whole, and sized
    assertTrue(custom.contains("\"tx\": \"" + transaction().base64EncodeToString() + '"'), custom);
    assertTrue(custom.contains("\"size\": " + transaction().size()), custom);
    assertTrue(custom.contains("\"failedIx\""), custom);
    assertTrue(custom.contains("Custom"), custom);

    // a non-custom instruction error renders the raw transaction error too
    final var generic = new software.sava.rpc.json.http.response.TransactionError.InstructionError(
        0, new software.sava.rpc.json.http.response.IxError.GenericError());
    final var genericFormatted = FormatUtil.formatTransactionResult(result(generic, null, null));
    assertTrue(genericFormatted.contains("\"failedIx\""), genericFormatted);
    assertTrue(genericFormatted.contains("GenericError"), genericFormatted);

    // a transaction-level error has no failed instruction to name; the error
    // block is indented one space like the success form
    final var expired = FormatUtil.formatTransactionResult(
        result(software.sava.services.solana.transactions.TransactionResult.EXPIRED, null, null));
    assertFalse(expired.contains("failedIx"), expired);
    assertTrue(expired.contains("EXPIRED"), expired);
    assertTrue(expired.startsWith(" "), expired);
  }

  @Test
  void durationsFormatWithoutThePtPrefix() {
    assertEquals("1M30S", FormatUtil.formatDuration(java.time.Duration.ofSeconds(90)));
    assertEquals("2M", FormatUtil.formatDuration(
        java.time.Duration.ofSeconds(150), java.time.temporal.ChronoUnit.MINUTES)
    );
    assertEquals("3S", FormatUtil.formatDuration(3_444L, java.time.temporal.ChronoUnit.SECONDS));
  }

  @Test
  void fixedLengthStringsTrimTrailingPadding() {
    final byte[] padded = new byte[8];
    padded[0] = 'G';
    padded[1] = 'M';
    padded[2] = ' ';
    assertEquals("GM", FormatUtil.parseFixLengthString(padded));
    final byte[] empty = new byte[4];
    assertEquals(new String(empty), FormatUtil.parseFixLengthString(empty));
    assertEquals("GLAM", FormatUtil.parseFixLengthString(
        "GLAM".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
    );
    // a single leading character: the scan must include index zero
    final byte[] single = new byte[4];
    single[0] = 'X';
    assertEquals("X", FormatUtil.parseFixLengthString(single));
  }
}
