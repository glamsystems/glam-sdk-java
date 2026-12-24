package systems.glam.services.execution;

import software.sava.core.tx.Instruction;
import software.sava.core.tx.Transaction;
import software.sava.rpc.json.http.request.Commitment;
import software.sava.rpc.json.http.response.TransactionError;
import software.sava.rpc.json.http.response.TxSimulation;
import software.sava.services.solana.transactions.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.Function;

/// Simulates each batch and never signs or sends one. A batch that does not fit a transaction, fails
/// its simulation or cannot be simulated is reported as ravina's own service reports it. A result
/// without an error carries no signature and no attempts, and its transaction is the simulated one.
///
/// `beforeSend` is not called: it prepares a transaction for a send, and may sign it.
public record DryRunInstructionService(TransactionProcessor transactionProcessor) implements InstructionService {

  /// What ravina reports for a transaction it requested no compute units for; its constant is not public.
  private static final int MAX_COMPUTE_UNIT_LIMIT = 1_400_000;

  @Override
  public TransactionResult processInstructions(final double cuBudgetMultiplier,
                                               final List<Instruction> instructions,
                                               final TxConfig txConfig,
                                               final Function<Transaction, Transaction> beforeSend,
                                               final BigDecimal maxLamportPriorityFee,
                                               final Commitment awaitCommitment,
                                               final Commitment awaitCommitmentOnError,
                                               final boolean verifyExpired,
                                               final boolean retrySend,
                                               final int maxRetriesAfterExpired,
                                               final String logContext) {
    // refuses a negative cap, which ravina's service does before it spends a request
    SimulationFutures.priorityFeeLamports(maxLamportPriorityFee, 0, 0);
    final var simulationFutures = transactionProcessor.simulateAndEstimate(Commitment.FINALIZED, instructions, txConfig);
    if (simulationFutures.exceedsSizeLimit()) {
      return refused(simulationFutures, null, TransactionResult.SIZE_LIMIT_EXCEEDED);
    }
    final var simulation = simulationFutures.simulationFuture().join();
    final var error = simulation.error();
    if (error != null) {
      return refused(simulationFutures, simulation, error);
    }
    return unsent(
        simulationFutures, false,
        SimulationFutures.cuBudget(cuBudgetMultiplier, simulation), simulationFutures.cuPrice(),
        simulation, null
    );
  }

  private static TransactionResult refused(final SimulationFutures simulationFutures,
                                           final TxSimulation simulation,
                                           final TransactionError error) {
    return unsent(simulationFutures, true, MAX_COMPUTE_UNIT_LIMIT, 0, simulation, error);
  }

  private static TransactionResult unsent(final SimulationFutures simulationFutures,
                                          final boolean simulationFailed,
                                          final int cuBudget,
                                          final long cuPrice,
                                          final TxSimulation simulation,
                                          final TransactionError error) {
    return new TransactionResult(
        simulationFutures.instructions(),
        simulationFailed,
        cuBudget, cuPrice,
        simulationFutures.transaction(), simulationFutures.base64Length(),
        simulation, error,
        null, null
    );
  }
}
