package systems.glam.services.tests;

import software.sava.rpc.json.http.client.SolanaRpcClient;
import software.sava.services.core.remote.call.Backoff;
import software.sava.services.core.remote.load_balance.BalancedItem;
import software.sava.services.core.remote.load_balance.LoadBalancer;
import software.sava.services.core.request_capacity.CapacityConfig;
import software.sava.services.solana.remote.call.CallWeights;
import software.sava.services.solana.remote.call.RpcCaller;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

public final class RpcCallers {

  @FunctionalInterface
  public interface Answer {
    Object answer(String method, Object[] args);
  }

  private RpcCallers() {
  }

  /// A caller over one client whose every request completes at once with what `answer` returns, with
  /// capacity no call waits on.
  public static RpcCaller answering(final ExecutorService executor, final Answer answer) {
    final var client = (SolanaRpcClient) Proxy.newProxyInstance(
        SolanaRpcClient.class.getClassLoader(),
        new Class<?>[]{SolanaRpcClient.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "toString" -> "scripted client";
          case "hashCode" -> System.identityHashCode(proxy);
          case "equals" -> proxy == args[0];
          default -> CompletableFuture.completedFuture(answer.answer(method.getName(), args));
        }
    );
    final var second = Duration.ofSeconds(1);
    final var capacity = new CapacityConfig(0, 100_000, second, 8, second, second, second, second);
    final var item = BalancedItem.createItem(
        client, capacity.createHttpResponseMonitor("scripted client"), Backoff.single(TimeUnit.MILLISECONDS, 0)
    );
    return new RpcCaller(executor, LoadBalancer.createBalancer(item), CallWeights.createDefault());
  }
}
