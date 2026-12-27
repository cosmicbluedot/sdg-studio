package dev.sdg.core.plugin;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.security.JdbcSecurityValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

/**
 * Two-tier SPI registry supporting:
 * <ul>
 *   <li>Tier 1: AOT/classpath {@link ServiceLoader} discovery across {@code META-INF/services/*}</li>
 *   <li>Tier 2: JVM isolated {@link URLClassLoader} loading from a {@code plugins/} directory</li>
 * </ul>
 * Fails fast with {@link UnsupportedOperationException} if Tier-2 directory loading is requested
 * inside a GraalVM native-image runtime.
 */
@PublicApi
public final class PluginRegistry implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PluginRegistry.class);
    private static final String NATIVE_IMAGE_PROPERTY = "org.graalvm.nativeimage.imagecode";

    private static final PluginRegistry GLOBAL = new PluginRegistry(true);

    private final Map<String, DatabaseDialect> dialects = new ConcurrentHashMap<>();
    private final Map<String, RowSinkProvider> rowSinks = new ConcurrentHashMap<>();
    private final List<BulkWriterProvider> bulkWriters = new CopyOnWriteArrayList<>();
    private final Map<String, PayloadRenderer> payloadRenderers = new ConcurrentHashMap<>();
    private final Map<String, CustomRuleProvider> customRules = new ConcurrentHashMap<>();
    private final List<URLClassLoader> pluginClassLoaders = new CopyOnWriteArrayList<>();

    private PluginRegistry(boolean loadTier1) {
        if (loadTier1) {
            discoverFromClassLoader(PluginRegistry.class.getClassLoader(), false);
        }
    }

    static PluginRegistry global() {
        return GLOBAL;
    }

    public static PluginRegistry createIsolated() {
        return new PluginRegistry(false);
    }

    /**
     * Exact equivalent of GraalVM {@code ImageInfo.inImageRuntimeCode()} without external SDK deps.
     */
    public static boolean isNativeImageRuntime() {
        return "runtime".equals(System.getProperty(NATIVE_IMAGE_PROPERTY));
    }

    public static int loadFromDirectory(Path pluginsDir) throws IOException {
        return GLOBAL.loadDirectory(pluginsDir);
    }

    public int loadDirectory(Path pluginsDir) throws IOException {
        if (pluginsDir == null) {
            return 0;
        }
        if (isNativeImageRuntime()) {
            throw new UnsupportedOperationException(
                    "Dynamic plugin loading from --plugins-dir is not supported in GraalVM native-image runtime.");
        }
        if (!Files.exists(pluginsDir)) {
            return 0;
        }
        if (!Files.isDirectory(pluginsDir)) {
            throw new IllegalArgumentException("Plugins path is not a directory: " + pluginsDir);
        }

        Path rootReal = pluginsDir.toRealPath();
        int loaded = 0;

        List<URL> rootJars = new ArrayList<>();
        List<Path> subDirs = new ArrayList<>();
        try (Stream<Path> entries = Files.list(rootReal)) {
            for (Path entry : entries.sorted().toList()) {
                Path realEntry = entry.toRealPath();
                if (!realEntry.startsWith(rootReal)) {
                    throw new SecurityException("Plugin path escapes plugins directory: " + entry);
                }
                if (Files.isRegularFile(realEntry) && fileName(realEntry).endsWith(".jar")) {
                    rootJars.add(realEntry.toUri().toURL());
                } else if (Files.isDirectory(realEntry)) {
                    subDirs.add(realEntry);
                }
            }
        }

        if (!rootJars.isEmpty()) {
            loaded += loadPluginJarGroup(rootJars);
        }
        for (Path subDir : subDirs) {
            List<URL> subJars = new ArrayList<>();
            try (Stream<Path> files = Files.list(subDir)) {
                for (Path f : files.sorted().toList()) {
                    Path realJar = f.toRealPath();
                    if (!realJar.startsWith(subDir) || !realJar.startsWith(rootReal)) {
                        throw new SecurityException("Plugin JAR escapes plugins directory: " + f);
                    }
                    if (Files.isRegularFile(realJar) && fileName(realJar).endsWith(".jar")) {
                        subJars.add(realJar.toUri().toURL());
                    }
                }
            }
            if (!subJars.isEmpty()) {
                loaded += loadPluginJarGroup(subJars);
            }
        }
        return loaded;
    }

    private int loadPluginJarGroup(List<URL> jarUrls) {
        URLClassLoader loader = new URLClassLoader(jarUrls.toArray(URL[]::new), PluginRegistry.class.getClassLoader());
        pluginClassLoaders.add(loader);
        int count = discoverFromClassLoader(loader, true);
        log.debug("Discovered {} plugin SPI implementations from {}", count, jarUrls);
        return count;
    }

    private static String fileName(Path path) {
        Path fn = path == null ? null : path.getFileName();
        return fn == null ? "" : fn.toString();
    }

    private int discoverFromClassLoader(ClassLoader classLoader, boolean tier2Only) {
        int count = 0;
        for (DatabaseDialect dialect : ServiceLoader.load(DatabaseDialect.class, classLoader)) {
            if (tier2Only && dialect.getClass().getClassLoader() != classLoader) continue;
            registerDialectInternal(dialect, tier2Only);
            count++;
        }
        for (RowSinkProvider sink : ServiceLoader.load(RowSinkProvider.class, classLoader)) {
            if (tier2Only && sink.getClass().getClassLoader() != classLoader) continue;
            registerRowSink(sink);
            count++;
        }
        for (BulkWriterProvider writer : ServiceLoader.load(BulkWriterProvider.class, classLoader)) {
            if (tier2Only && writer.getClass().getClassLoader() != classLoader) continue;
            registerBulkWriter(writer);
            count++;
        }
        for (PayloadRenderer renderer : ServiceLoader.load(PayloadRenderer.class, classLoader)) {
            if (tier2Only && renderer.getClass().getClassLoader() != classLoader) continue;
            registerRenderer(renderer);
            count++;
        }
        for (CustomRuleProvider rule : ServiceLoader.load(CustomRuleProvider.class, classLoader)) {
            if (tier2Only && rule.getClass().getClassLoader() != classLoader) continue;
            registerCustomRule(rule);
            count++;
        }
        return count;
    }

    private void registerDialectInternal(DatabaseDialect dialect, boolean propagateToDialectRegistry) {
        Objects.requireNonNull(dialect, "dialect must not be null");
        if (propagateToDialectRegistry) {
            for (String prefix : dialect.capabilities().jdbcUrlPrefixes()) {
                JdbcSecurityValidator.registerPluginPrefix(prefix);
            }
            DialectRegistry.register(dialect);
        }
        dialects.put(dialect.dialectId().id(), dialect);
    }

    public void registerDialectInstance(DatabaseDialect dialect) {
        registerDialectInternal(dialect, true);
    }

    public void registerRowSink(RowSinkProvider provider) {
        Objects.requireNonNull(provider, "RowSinkProvider must not be null");
        String key = normalizeKey(provider.formatId(), "formatId");
        rowSinks.put(key, provider);
    }

    public void registerBulkWriter(BulkWriterProvider provider) {
        Objects.requireNonNull(provider, "BulkWriterProvider must not be null");
        bulkWriters.add(provider);
    }

    public void registerRenderer(PayloadRenderer renderer) {
        Objects.requireNonNull(renderer, "PayloadRenderer must not be null");
        String key = normalizeKey(renderer.rendererId(), "rendererId");
        payloadRenderers.put(key, renderer);
    }

    public void registerCustomRule(CustomRuleProvider provider) {
        Objects.requireNonNull(provider, "CustomRuleProvider must not be null");
        String key = normalizeKey(provider.ruleType(), "ruleType");
        customRules.put(key, provider);
    }

    public static void registerDialect(DatabaseDialect dialect) {
        GLOBAL.registerDialectInstance(dialect);
    }

    public static void registerRowSinkProvider(RowSinkProvider provider) {
        GLOBAL.registerRowSink(provider);
    }

    public static void registerBulkWriterProvider(BulkWriterProvider provider) {
        GLOBAL.registerBulkWriter(provider);
    }

    public static void registerPayloadRenderer(PayloadRenderer renderer) {
        GLOBAL.registerRenderer(renderer);
    }

    public static void registerCustomRuleProvider(CustomRuleProvider provider) {
        GLOBAL.registerCustomRule(provider);
    }

    public static Optional<RowSinkProvider> findRowSinkProvider(String formatId) {
        return GLOBAL.lookupRowSinkProvider(formatId);
    }

    public Optional<RowSinkProvider> lookupRowSinkProvider(String formatId) {
        if (formatId == null || formatId.isBlank()) return Optional.empty();
        return Optional.ofNullable(rowSinks.get(formatId.trim().toUpperCase(Locale.ROOT)));
    }

    public static Optional<BulkWriterProvider> findBulkWriter(DialectId dialectId, Map<String, String> options) {
        return GLOBAL.lookupBulkWriter(dialectId, options);
    }

    public Optional<BulkWriterProvider> lookupBulkWriter(DialectId dialectId, Map<String, String> options) {
        if (dialectId == null) return Optional.empty();
        Map<String, String> safeOpts = options == null ? Map.of() : options;
        for (BulkWriterProvider provider : bulkWriters) {
            if (dialectId.equals(provider.dialectId()) && provider.supports(dialectId, safeOpts)) {
                return Optional.of(provider);
            }
        }
        return Optional.empty();
    }

    public static Optional<PayloadRenderer> findPayloadRenderer(String rendererId) {
        return GLOBAL.lookupPayloadRenderer(rendererId);
    }

    public Optional<PayloadRenderer> lookupPayloadRenderer(String rendererId) {
        if (rendererId == null || rendererId.isBlank()) return Optional.empty();
        return Optional.ofNullable(payloadRenderers.get(rendererId.trim().toUpperCase(Locale.ROOT)));
    }

    public static Optional<CustomRuleProvider> findCustomRuleProvider(String ruleType) {
        return GLOBAL.lookupCustomRuleProvider(ruleType);
    }

    public Optional<CustomRuleProvider> lookupCustomRuleProvider(String ruleType) {
        if (ruleType == null || ruleType.isBlank()) return Optional.empty();
        return Optional.ofNullable(customRules.get(ruleType.trim().toUpperCase(Locale.ROOT)));
    }

    public static Set<String> registeredSinkFormats() {
        return Collections.unmodifiableSet(GLOBAL.rowSinks.keySet());
    }

    public static Map<String, DatabaseDialect> registeredDialects() {
        return Collections.unmodifiableMap(GLOBAL.dialects);
    }

    public static void closeAll() throws IOException {
        GLOBAL.close();
    }

    @Override
    public void close() throws IOException {
        IOException firstError = null;
        for (URLClassLoader loader : pluginClassLoaders) {
            try {
                loader.close();
            } catch (IOException ex) {
                if (firstError == null) {
                    firstError = ex;
                } else {
                    firstError.addSuppressed(ex);
                }
            }
        }
        pluginClassLoaders.clear();
        if (firstError != null) {
            throw firstError;
        }
    }

    public void clearAllForTests() throws IOException {
        close();
        dialects.clear();
        rowSinks.clear();
        bulkWriters.clear();
        payloadRenderers.clear();
        customRules.clear();
    }

    private static String normalizeKey(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }
}
