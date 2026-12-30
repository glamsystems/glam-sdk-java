package systems.glam.sdk.idl.programs.glam.jupiter;

import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.meta.AccountMeta;
import software.sava.core.tx.Instruction;
import software.sava.idl.clients.kamino.KaminoAccounts;
import software.sava.idl.clients.kamino.lend.gen.KaminoLendingProgram;
import software.sava.idl.clients.kamino.lend.gen.types.Reserve;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/// The accounts refreshing one Kamino reserve takes, as the lending program's `refresh_reserves_batch`
/// lists them: the reserve itself, its lending market, three positions the program skips since Kamino Lend
/// 1.29.0 prices from Scope alone, and the Scope feed the reserve's own configuration names. A position
/// with nothing to name carries the lending program's address, which is how the program reads none.
///
/// A swap priced through a reserve (a `KaminoReserve` oracle in the global configuration) reads the
/// reserve's last price write, so the reserve is refreshed in front of the swap; see
/// [JupiterSwapContext#kaminoReserves()].
public record KaminoReserveRefresh(PublicKey reserve,
                                   PublicKey lendingMarket,
                                   PublicKey liquidityMint,
                                   PublicKey scopePrices) {

  /// The refresh accounts of a decoded reserve: the market and the Scope feed from its configuration, an
  /// empty feed reported as null. Kamino spells an empty position two ways, the all-zero key and
  /// its `nu111…` null key (the manager writes the latter into every unused position), and both are
  /// read as empty here.
  ///
  /// @throws IllegalArgumentException if the reserve names no lending market, since the instruction has a
  ///                                  market account in every reserve's second position
  public static KaminoReserveRefresh of(final Reserve reserve) {
    final var lendingMarket = named(reserve.lendingMarket());
    if (lendingMarket == null) {
      throw new IllegalArgumentException("Reserve " + reserve._address() + " names no lending market, so it cannot be refreshed.");
    }
    return new KaminoReserveRefresh(
        reserve._address(),
        lendingMarket,
        reserve.liquidity().mintPubkey(),
        named(reserve.config().tokenInfo().scopeConfiguration().priceFeed())
    );
  }

  private static PublicKey named(final PublicKey slot) {
    return KaminoAccounts.isNullKey(slot) ? null : slot;
  }

  /// This reserve's six accounts in the order the batch declares them: the reserve writable, then the market,
  /// the three skipped positions and the Scope feed read-only.
  public List<AccountMeta> accounts(final PublicKey lendingProgram) {
    final var none = AccountMeta.createRead(lendingProgram);
    return List.of(
        AccountMeta.createWrite(reserve),
        AccountMeta.createRead(lendingMarket),
        none,
        none,
        none,
        scopePrices == null ? none : AccountMeta.createRead(scopePrices)
    );
  }

  /// One `refresh_reserves_batch` over `reserves` in order, each reserve once, with the price updates the
  /// swap's pricing reads not skipped.
  public static Instruction refreshInstruction(final AccountMeta invokedLendingProgram,
                                               final Collection<KaminoReserveRefresh> reserves) {
    final var lendingProgram = invokedLendingProgram.publicKey();
    final var accounts = new ArrayList<AccountMeta>();
    final var seen = new ArrayList<PublicKey>();
    for (final var refresh : reserves) {
      if (!seen.contains(refresh.reserve())) {
        seen.add(refresh.reserve());
        accounts.addAll(refresh.accounts(lendingProgram));
      }
    }
    return KaminoLendingProgram.refreshReservesBatch(invokedLendingProgram, false).extraAccounts(accounts);
  }
}
