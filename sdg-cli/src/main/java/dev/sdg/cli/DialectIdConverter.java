package dev.sdg.cli;

import dev.sdg.core.dialect.DialectId;
import picocli.CommandLine.ITypeConverter;

/**
 * Picocli converter parsing built-in, Tier-A, and plugin {@link DialectId} values.
 */
public final class DialectIdConverter implements ITypeConverter<DialectId> {

    @Override
    public DialectId convert(String value) {
        return DialectId.of(value);
    }
}
