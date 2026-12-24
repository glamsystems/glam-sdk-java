package systems.glam.sdk;

import org.junit.jupiter.api.Test;
import systems.glam.sdk.tests.MappingFixtures;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/// Each seed of the `mappingIndex` fuzz target holds the shape it is named for. A seed is held to
/// its exact text: the parser under test admits malformed delimiters, null lists and bytes after
/// the index, so what it reads cannot tell a seed from a malformed copy.
final class MappingIndexSeedTests {

  private static byte[] seed(final String name, final String text) {
    final byte[] json = MappingFixtures.read("fuzz/mappingIndex/" + name);
    assertEquals(text, new String(json, StandardCharsets.UTF_8));
    return json;
  }

  @Test
  void theIndexSeedIsAdmittedWithBothEnvironmentsFiles() {
    final byte[] json = seed("index.json", """
        {
          "source": "glamsystems/ix-mapper-ts@69d029cc0e2288c4b97827e89ed00e8bb190f5ff",
          "production": ["11111111111111111111111111111111.json", "KLend2g3cP87fffoy8q1mQqGKjrxjC8boSyAYavgmjD.json"],
          "staging": ["11111111111111111111111111111111.json", "Stake11111111111111111111111111111111111111.json"]
        }
        """
    );
    assertEquals(
        new EmbeddedMappings.Index(
            "glamsystems/ix-mapper-ts@69d029cc0e2288c4b97827e89ed00e8bb190f5ff",
            List.of("11111111111111111111111111111111.json", "KLend2g3cP87fffoy8q1mQqGKjrxjC8boSyAYavgmjD.json"),
            List.of("11111111111111111111111111111111.json", "Stake11111111111111111111111111111111111111.json")
        ),
        EmbeddedMappings.parseIndex(json)
    );
  }

  @Test
  void theEmptySetsSeedIsAdmittedWithNoFiles() {
    final byte[] json = seed("empty-sets", "{\"source\": \"s\", \"production\": [], \"staging\": []}\n");
    assertEquals(new EmbeddedMappings.Index("s", List.of(), List.of()), EmbeddedMappings.parseIndex(json));
  }

  @Test
  void theEmptyObjectSeedHasNoMemberAndIsRefusedForAllThree() {
    final byte[] json = seed("empty-object", "{}\n");
    final var refused = assertThrows(IllegalStateException.class, () -> EmbeddedMappings.parseIndex(json));
    assertEquals(EmbeddedMappings.INDEX_RESOURCE + " must name source, production and staging.", refused.getMessage());
  }

  @Test
  void thePathInNameSeedIsRefusedForANameThatLeavesTheSet() {
    final byte[] json = seed("path-in-name", "{\"source\": \"s\", \"production\": [\"../x.json\"], \"staging\": []}\n");
    final var refused = assertThrows(IllegalStateException.class, () -> EmbeddedMappings.parseIndex(json));
    assertEquals(
        EmbeddedMappings.INDEX_RESOURCE + " production names ../x.json, which is not a document file name.",
        refused.getMessage()
    );
  }
}
