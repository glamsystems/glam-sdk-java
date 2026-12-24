package systems.glam.services.config;

import software.sava.services.core.config.PropertiesParser;
import software.sava.services.core.config.ServiceConfigUtil;
import systems.comodal.jsoniter.FieldBufferPredicate;
import systems.comodal.jsoniter.JsonIterator;

import java.time.Duration;
import java.util.Properties;
import java.util.function.Supplier;

import static systems.comodal.jsoniter.JsonIterator.fieldEquals;

public record DefensivePollingConfig(Duration globalConfig,
                                     Duration glamStateAccounts,
                                     Duration stakePools,
                                     Duration kaminoScope) {

  private static final Duration EIGHT_HOURS = Duration.ofHours(8);

  public static DefensivePollingConfig parseConfig(final Properties properties) {
    return parseConfig("", properties);
  }

  public static DefensivePollingConfig parseConfig(final String prefix, final Properties properties) {
    final var parser = new DefensivePollingConfig.Parser();
    parser.parseProperties(prefix, properties);
    return parser.get();
  }

  public static DefensivePollingConfig parseConfig(final JsonIterator ji) {
    return ji.parseObject(new DefensivePollingConfig.Parser());
  }

  public static DefensivePollingConfig createDefaultConfig() {
    return new DefensivePollingConfig(
        Duration.ofMinutes(1),
        EIGHT_HOURS,
        Duration.ofHours(12),
        EIGHT_HOURS
    );
  }

  private static final class Parser extends PropertiesParser implements FieldBufferPredicate,
      Supplier<DefensivePollingConfig> {

    private Duration globalConfig;
    private Duration glamStateAccounts;
    private Duration stakePools;
    private Duration kaminoScope;

    private Parser() {
    }

    private void parseProperties(final String prefix, final Properties properties) {
      final var p = propertyPrefix(prefix);
      this.globalConfig = parseDuration(properties, p, "globalConfig");
      this.glamStateAccounts = parseDuration(properties, p, "glamStateAccounts");
      this.stakePools = parseDuration(properties, p, "stakePools");
      this.kaminoScope = parseDuration(properties, p, "kaminoScope");
    }

    @Override
    public DefensivePollingConfig get() {
      if (globalConfig == null) {
        globalConfig = Duration.ofMinutes(1);
      }
      if (glamStateAccounts == null) {
        glamStateAccounts = EIGHT_HOURS;
      }
      if (stakePools == null) {
        stakePools = Duration.ofHours(12);
      }
      if (kaminoScope == null) {
        kaminoScope = EIGHT_HOURS;
      }
      return new DefensivePollingConfig(globalConfig, glamStateAccounts, stakePools, kaminoScope);
    }

    @Override
    public boolean test(final char[] buf, final int offset, final int len, final JsonIterator ji) {
      if (fieldEquals("globalConfig", buf, offset, len)) {
        globalConfig = ServiceConfigUtil.parseDuration(ji);
      } else if (fieldEquals("glamStateAccounts", buf, offset, len)) {
        glamStateAccounts = ServiceConfigUtil.parseDuration(ji);
      } else if (fieldEquals("stakePools", buf, offset, len)) {
        stakePools = ServiceConfigUtil.parseDuration(ji);
      } else if (fieldEquals("kaminoScope", buf, offset, len)) {
        kaminoScope = ServiceConfigUtil.parseDuration(ji);
      } else {
        throw new IllegalStateException("Unknown DefensivePollingConfig field " + new String(buf, offset, len));
      }
      return true;
    }
  }
}
