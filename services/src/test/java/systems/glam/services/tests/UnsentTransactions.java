package systems.glam.services.tests;

import software.sava.core.accounts.PublicKey;
import software.sava.core.tx.Instruction;
import software.sava.core.tx.Transaction;
import software.sava.rpc.json.http.request.Commitment;
import software.sava.rpc.json.http.response.LatestBlockHash;
import software.sava.rpc.json.http.response.TxSimulation;
import software.sava.services.solana.config.ChainItemFormatter;
import software.sava.services.solana.transactions.SimulationFutures;
import software.sava.services.solana.transactions.TransactionProcessor;
import software.sava.services.solana.transactions.TxConfig;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

/// A transaction processor that simulates as it is told and can build a transaction, but fails the
/// test on any other call, every signing and sending one among them. `calls` names each call but
/// the two getters', so that a test can also refuse the steps that lead up to a signature.
public final class UnsentTransactions {

  @FunctionalInterface
  public interface Simulation {
    SimulationFutures simulate(Commitment commitment, List<Instruction> instructions, TxConfig txConfig);
  }

  public final List<String> calls = new CopyOnWriteArrayList<>();
  public final TransactionProcessor processor;

  /// Every simulation succeeds.
  public static UnsentTransactions simulating(final PublicKey feePayer) {
    final var simulation = new TxSimulation(
        null, null, OptionalLong.empty(), 77_777,
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
        null, OptionalInt.of(100_000), null, null
    );
    return new UnsentTransactions(feePayer, (commitment, instructions, txConfig) -> new SimulationFutures(
        commitment, instructions, txConfig, Transaction.createTx(feePayer, instructions), 1_234,
        CompletableFuture.completedFuture(simulation), CompletableFuture.completedFuture(BigDecimal.valueOf(25))
    )
    );
  }

  public UnsentTransactions(final PublicKey feePayer, final Simulation simulation) {
    final var formatter = ChainItemFormatter.createDefault();
    this.processor = (TransactionProcessor) Proxy.newProxyInstance(
        TransactionProcessor.class.getClassLoader(),
        new Class<?>[]{TransactionProcessor.class},
        (_, method, args) -> {
          final var name = method.getName();
          if (name.equals("feePayer")) {
            return feePayer;
          } else if (name.equals("formatter")) {
            return formatter;
          }
          calls.add(name);
          if (name.equals("simulateAndEstimate") && args.length == 3) {
            @SuppressWarnings("unchecked") final var instructions = (List<Instruction>) args[1];
            return simulation.simulate((Commitment) args[0], instructions, (TxConfig) args[2]);
          } else if (name.equals("createTransaction") && args.length == 4) {
            return ((SimulationFutures) args[0]).createTransaction((BigDecimal) args[1], (int) args[2], (int) args[3]);
          } else if (name.equals("setBlockHash") && args[1] instanceof LatestBlockHash blockHash) {
            ((Transaction) args[0]).setRecentBlockHash(blockHash.blockHash());
            return blockHash.lastValidBlockHeight();
          }
          throw new AssertionError("nothing may be signed or sent, but " + name + " was called");
        }
    );
  }
}
