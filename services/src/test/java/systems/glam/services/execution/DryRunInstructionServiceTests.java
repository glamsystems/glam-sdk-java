package systems.glam.services.execution;

import org.junit.jupiter.api.Test;
import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.meta.AccountMeta;
import software.sava.core.tx.Instruction;
import software.sava.core.tx.Transaction;
import software.sava.rpc.json.http.request.Commitment;
import software.sava.rpc.json.http.response.TransactionError;
import software.sava.rpc.json.http.response.TxSimulation;
import software.sava.services.solana.transactions.*;
import systems.glam.services.tests.UnsentTransactions;
import systems.glam.services.tests.Workers;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static software.sava.rpc.json.http.request.Commitment.FINALIZED;

/// The refusals are held to ravina's own service over the same transaction processor: neither
/// reaches a signature, so whatever the one answers or throws the other must too.
final class DryRunInstructionServiceTests {

  private static final PublicKey FEE_PAYER = PublicKey.fromBase58Encoded("F1oQY1jbdiJyxxeeuMBF2NsUckboyWo6TSXNqzJbrhxs");
  private static final PublicKey PROGRAM = PublicKey.fromBase58Encoded("9fkan2jCsS7Xq3fLqgxgZT5pDCbj2MhQ5MAoEKSHrcAT");
  private static final TransactionError ERROR = new TransactionError.Unknown("the simulation failed");
  private static final BigDecimal MAX_FEE = BigDecimal.valueOf(42_000);
  private static final CompletableFuture<BigDecimal> FEE_ESTIMATE = CompletableFuture.completedFuture(BigDecimal.valueOf(25));

  private static List<Instruction> instructions(final int dataLength) {
    return List.of(Instruction.createInstruction(
        AccountMeta.createInvoked(PROGRAM), List.of(AccountMeta.createWritableSigner(FEE_PAYER)), new byte[dataLength]
    ));
  }

  private static TxSimulation simulation(final TransactionError error) {
    return new TxSimulation(
        null, error, OptionalLong.empty(), 77_777,
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
        null, OptionalInt.of(100_000), null, null
    );
  }

  private static UnsentTransactions transactions(final CompletableFuture<TxSimulation> simulation,
                                                 final CompletableFuture<BigDecimal> feeEstimate) {
    return new UnsentTransactions(FEE_PAYER, (commitment, instructions, txConfig) -> new SimulationFutures(
        commitment, instructions, txConfig, Transaction.createTx(FEE_PAYER, instructions), 1_234, simulation, feeEstimate
    )
    );
  }

  private static TransactionResult process(final InstructionService service,
                                           final List<Instruction> instructions,
                                           final BigDecimal maxLamportPriorityFee) throws InterruptedException {
    return service.processInstructions(
        1.2, instructions, TxConfig.DEFAULT, Function.identity(), maxLamportPriorityFee,
        FINALIZED, FINALIZED, true, true, 3, "test"
    );
  }

  private static InstructionService ravinasOwn(final UnsentTransactions transactions) {
    final var monitor = (TxMonitorService) Proxy.newProxyInstance(
        TxMonitorService.class.getClassLoader(),
        new Class<?>[]{TxMonitorService.class},
        (_, method, _) -> {
          if (method.getName().equals("stopped")) {
            return false;
          }
          throw new AssertionError(method.getName());
        }
    );
    return InstructionService.createService(null, transactions.processor, null, null, monitor);
  }

  @Test
  void aSimulatedBatchCarriesWhatWasMeasuredAndNoTraceOfASend() throws InterruptedException {
    record Simulated(Commitment commitment, List<Instruction> instructions, TxConfig txConfig) {
    }
    final var simulated = new ArrayList<Simulated>();
    final var transactions = new UnsentTransactions(FEE_PAYER, (commitment, instructions, txConfig) -> {
      simulated.add(new Simulated(commitment, instructions, txConfig));
      return new SimulationFutures(
          commitment, instructions, txConfig, Transaction.createTx(FEE_PAYER, instructions), 1_234,
          CompletableFuture.completedFuture(simulation(null)), FEE_ESTIMATE
      );
    }
    );
    final var instructions = instructions(3);
    final var txConfig = new TxConfig(64 * 1_024);

    final var result = new DryRunInstructionService(transactions.processor).processInstructions(
        1.2, instructions, txConfig,
        transaction -> fail("a hook that prepares a send may sign: " + transaction),
        MAX_FEE, FINALIZED, FINALIZED, true, true, 3, "test"
    );

    assertEquals(List.of(new Simulated(FINALIZED, instructions, txConfig)), simulated);
    assertEquals(List.of("simulateAndEstimate"), transactions.calls);
    assertNull(result.error());
    assertNull(result.sig());
    assertNull(result.formattedSig());
    assertEquals(List.of(), result.attempts());
    assertFalse(result.simulationFailed());
    assertEquals(instructions, result.instructions());
    assertEquals(120_000, result.cuBudget());
    assertEquals(25L, result.cuPrice());
    assertArrayEquals(Transaction.createTx(FEE_PAYER, instructions).serialized(), result.transaction().serialized());
    assertEquals(1_234, result.base64Length());
    assertEquals(simulation(null), result.txSimulation());
  }

  private static void assertReportedAsRavinaDoes(final TransactionError expected,
                                                 final SimulationFutures simulationFutures) throws InterruptedException {
    final var transactions = new UnsentTransactions(FEE_PAYER, (_, _, _) -> simulationFutures);
    final var instructions = simulationFutures.instructions();
    final var result = process(new DryRunInstructionService(transactions.processor), instructions, MAX_FEE);
    assertSame(expected, result.error());
    assertEquals(process(ravinasOwn(transactions), instructions, MAX_FEE), result);
    assertEquals(List.of("simulateAndEstimate", "simulateAndEstimate"), transactions.calls);
  }

  @Test
  void aRefusedBatchIsReportedAsRavinaReportsIt() throws InterruptedException {
    final var oversize = instructions(5_000);
    assertReportedAsRavinaDoes(TransactionResult.SIZE_LIMIT_EXCEEDED, new SimulationFutures(
            FINALIZED, oversize, TxConfig.DEFAULT, Transaction.createTx(FEE_PAYER, oversize), 6_789, null, null
        )
    );
    // instructions no v1 transaction can encode have no transaction at all
    assertReportedAsRavinaDoes(TransactionResult.SIZE_LIMIT_EXCEEDED, new SimulationFutures(
            FINALIZED, oversize, TxConfig.DEFAULT, null, 0, null, null
        )
    );
    final var instructions = instructions(3);
    assertReportedAsRavinaDoes(ERROR, new SimulationFutures(
            FINALIZED, instructions, TxConfig.DEFAULT, Transaction.createTx(FEE_PAYER, instructions), 1_234,
            CompletableFuture.completedFuture(simulation(ERROR)), FEE_ESTIMATE
        )
    );
  }

  /// A simulation or a fee estimate that could not be had ends the call, as in ravina, whose service
  /// needs both before it builds the transaction to send.
  @Test
  void aFailedRequestEndsTheCallAsInRavina() {
    final var failure = new IllegalStateException("the endpoint is down");
    final var simulated = CompletableFuture.completedFuture(simulation(null));
    for (final var transactions : List.of(
        transactions(CompletableFuture.failedFuture(failure), FEE_ESTIMATE),
        transactions(simulated, CompletableFuture.failedFuture(failure))
    )) {
      for (final var service : List.of(ravinasOwn(transactions), new DryRunInstructionService(transactions.processor))) {
        final var thrown = assertThrows(CompletionException.class, () -> process(service, instructions(3), MAX_FEE));
        assertSame(failure, thrown.getCause());
      }
    }
  }

  @Test
  void aNegativeFeeCapIsRefusedBeforeAnyRequestAsInRavina() {
    final var transactions = transactions(CompletableFuture.completedFuture(simulation(null)), FEE_ESTIMATE);
    final var negative = BigDecimal.valueOf(-1);
    final var expected = assertThrows(IllegalArgumentException.class, () -> process(ravinasOwn(transactions), instructions(3), negative));
    final var thrown = assertThrows(
        IllegalArgumentException.class,
        () -> process(new DryRunInstructionService(transactions.processor), instructions(3), negative)
    );
    assertEquals(expected.getMessage(), thrown.getMessage());
    assertEquals(List.of(), transactions.calls);
  }

  /// The wait on a simulation does not answer an interrupt; it is kept for the caller's next wait.
  @Test
  void anInterruptIsKeptForTheCallerAsInRavina() throws InterruptedException {
    for (final boolean dryRun : new boolean[]{false, true}) {
      final var caller = Thread.currentThread();
      final var pending = new CompletableFuture<TxSimulation>();
      final var returned = new AtomicBoolean();
      // answers only once the call waits, so that it always waits with the interrupt set
      final var responder = new Thread(() -> {
        while (caller.getState() != Thread.State.WAITING && !returned.get()) {
          Thread.onSpinWait();
        }
        pending.complete(simulation(ERROR));
      }, "simulation-responder"
      );
      final var transactions = new UnsentTransactions(FEE_PAYER, (commitment, instructions, txConfig) -> {
        responder.start();
        return new SimulationFutures(
            commitment, instructions, txConfig, Transaction.createTx(FEE_PAYER, instructions), 1_234,
            pending, FEE_ESTIMATE
        );
      }
      );
      final var service = dryRun ? new DryRunInstructionService(transactions.processor) : ravinasOwn(transactions);
      Thread.currentThread().interrupt();
      final TransactionResult result;
      final boolean interrupted;
      try {
        result = process(service, instructions(3), MAX_FEE);
      } finally {
        interrupted = Thread.interrupted();
        returned.set(true);
        responder.join(Workers.FIXTURE_DEADLINE_MILLIS);
      }
      assertFalse(responder.isAlive());
      assertSame(ERROR, result.error());
      assertTrue(interrupted, "the interrupt must be left for the caller");
    }
  }
}
