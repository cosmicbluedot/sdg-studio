package dev.sdg.core.generator;

import net.datafaker.Faker;
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Random;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;

class FakerProviderRegistryTest {

    @Test
    void everyBuiltInPresetProducesNonBlankDeterministicValues() {
        assertThat(FakerProviderRegistry.allPresetIds().size()).isGreaterThanOrEqualTo(90);

        for (String preset : FakerProviderRegistry.allPresetIds()) {
            Faker fakerA = new Faker(Locale.US, new Random(12345L));
            Faker fakerB = new Faker(Locale.US, new Random(12345L));
            SplittableRandom rngA = new SplittableRandom(12345L);
            SplittableRandom rngB = new SplittableRandom(12345L);

            String first = FakerProviderRegistry.generate(preset, fakerA, rngA);
            String second = FakerProviderRegistry.generate(preset, fakerB, rngB);

            assertThat(first)
                    .as("Preset %s must produce a non-blank string", preset)
                    .isNotNull()
                    .isNotBlank();
            assertThat(first)
                    .as("Preset %s must be deterministic for the same seed", preset)
                    .isEqualTo(second);
        }
    }

    @Test
    void supportsLegacyAliasesAndFallbackDatafakerExpression() {
        Faker faker = new Faker(Locale.US, new Random(42L));
        SplittableRandom rng = new SplittableRandom(42L);

        assertThat(FakerProviderRegistry.generate("person.firstName", faker, rng)).isNotBlank();
        assertThat(FakerProviderRegistry.generate("internet.email", faker, rng)).contains("@");
        assertThat(FakerProviderRegistry.generate("phoneNumber.phoneNumber", faker, rng)).isNotBlank();
        assertThat(FakerProviderRegistry.generate("address.state", faker, rng)).isNotBlank();
        assertThat(FakerProviderRegistry.generate("color.name", faker, rng)).isNotBlank();
        // Unregistered custom Datafaker expression fallback
        assertThat(FakerProviderRegistry.generate("music.instrument", faker, rng)).isNotBlank();
    }
}
