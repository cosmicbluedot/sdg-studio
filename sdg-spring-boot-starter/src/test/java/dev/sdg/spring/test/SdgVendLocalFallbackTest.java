package dev.sdg.spring.test;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SdgVendLocalFallbackTest {

    @Test
    @SdgVend(projectFile = "classpath:sdg/sdg-project.yaml", rows = 3, seed = 2026L, format = "SQL")
    void vendsLocallyFromClasspathProjectFileWhenServerUrlIsUnset(VendingLease lease) {
        assertThat(lease.leaseId()).startsWith("local-");
        assertThat(lease.project()).isEqualTo("starter-h2-test");
        assertThat(lease.seed()).isEqualTo(2026L);
        assertThat(lease.servedFromPool()).isFalse();
        assertThat(lease.rowCounts()).containsEntry("customers", 3);
        assertThat(lease.tables().get("customers")).hasSize(3);
        assertThat(lease.formattedText()).contains("INSERT INTO");
    }

    @Test
    @SdgVend(
            project = "custom-name",
            projectFile = "sdg/sdg-project.yaml",
            rows = 2,
            tables = {"customers"},
            includeChildren = false
    )
    void vendsSubsetFromBareClasspathLocation(VendingLease lease) {
        assertThat(lease.project()).isEqualTo("custom-name");
        assertThat(lease.rowCounts()).containsEntry("customers", 2);
        assertThat(lease.tables()).doesNotContainKey("orders");
        assertThat(lease.formattedText()).isNull();
    }

    static class CaptureCtx implements ParameterResolver {
        @Override
        public boolean supportsParameter(ParameterContext pc, ExtensionContext ec) {
            return pc.getParameter().getType() == ExtensionContext.class;
        }

        @Override
        public Object resolveParameter(ParameterContext pc, ExtensionContext ec) {
            return ec;
        }
    }

    static class LocalFixtures {
        void holder(VendingLease lease) {}

        @SdgVend(projectFile = "classpath:in-memory-sdg.yaml", rows = 2)
        void inMemoryWithDdl() {}

        @SdgVend(projectFile = "classpath:in-memory-noddl.yaml", rows = 2)
        void inMemoryNoDdl() {}

        @SdgVend(projectFile = "classpath:in-memory-missing-ddl.yaml")
        void inMemoryMissingDdl() {}

        @SdgVend(projectFile = "classpath:sdg/does-not-exist.yaml")
        void missingProjectFile() {}
    }

    @Test
    @ExtendWith(CaptureCtx.class)
    void coversFilesystemNonFileResourceAndErrorPaths(ExtensionContext realCtx, @TempDir Path tempDir) throws Exception {
        String schemaSql = new ClassPathResource("sdg/schema.sql").getContentAsString(StandardCharsets.UTF_8);
        String projectYaml = new ClassPathResource("sdg/sdg-project.yaml").getContentAsString(StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("schema.sql"), schemaSql, StandardCharsets.UTF_8);
        Path fsYaml = tempDir.resolve("sdg-project.yaml");
        Files.writeString(fsYaml, projectYaml, StandardCharsets.UTF_8);

        // 1. Plain filesystem path & file: URI via vendLocal
        SdgVendExtension fsExt = new SdgVendExtension();
        Method holderMethod = LocalFixtures.class.getDeclaredMethod("holder", VendingLease.class);
        Parameter leaseParam = holderMethod.getParameters()[0];
        SdgVend fsAnn = proxyAnnotation(fsYaml.toString(), 2);
        VendingLease fsLease = fsExt.vendLocal(fsAnn, fsYaml.toString());
        assertThat(fsLease.rowCounts()).containsEntry("customers", 2);

        // Exercise file: URI branch too
        SdgVend uriAnn = proxyAnnotation(fsYaml.toUri().toString(), 1);
        VendingLease uriLease = fsExt.vendLocal(uriAnn, fsYaml.toUri().toString());
        assertThat(uriLease.rowCounts()).containsEntry("customers", 1);
        String memYamlWithDdl = """
                name: mem-ddl
                dialect: null
                seed: 11
                ddlFiles:
                  - schema.sql
                tables:
                  customers:
                    mode: GENERATE
                    rows: 2
                """;
        String memYamlNoDdl = """
                name: mem-noddl
                dialect: GENERIC
                seed: 12
                """;
        String memYamlMissingDdl = """
                name: mem-missing
                dialect: GENERIC
                ddlFiles:
                  - missing.sql
                """;

        ResourceLoader loader = new DefaultResourceLoader() {
            @Override
            public Resource getResource(String location) {
                if ("classpath:in-memory-sdg.yaml".equals(location)) {
                    return new NamedBytesResource("in-memory-sdg.yaml", memYamlWithDdl, schemaSql);
                }
                if ("classpath:in-memory-noddl.yaml".equals(location)) {
                    return new ByteArrayResource(memYamlNoDdl.getBytes(StandardCharsets.UTF_8));
                }
                if ("classpath:in-memory-missing-ddl.yaml".equals(location)) {
                    return new NamedBytesResource("in-memory-missing-ddl.yaml", memYamlMissingDdl, null);
                }
                return super.getResource(location);
            }
        };

        SdgVendExtension memExt = new SdgVendExtension(loader);
        ExtensionContext memCtx = wrapCtx(
                realCtx, LocalFixtures.class, LocalFixtures.class.getDeclaredMethod("inMemoryWithDdl"));
        memExt.beforeEach(memCtx);
        VendingLease memLease = (VendingLease) memExt.resolveParameter(paramCtx(leaseParam), memCtx);
        assertThat(memLease.rowCounts()).containsEntry("customers", 2);
        memExt.afterEach(memCtx);

        ExtensionContext noDdlCtx = wrapCtx(
                realCtx, LocalFixtures.class, LocalFixtures.class.getDeclaredMethod("inMemoryNoDdl"));
        memExt.beforeEach(noDdlCtx);
        VendingLease emptyLease = (VendingLease) memExt.resolveParameter(paramCtx(leaseParam), noDdlCtx);
        assertThat(emptyLease.tables()).isEmpty();
        memExt.afterEach(noDdlCtx);

        ExtensionContext missingDdlCtx = wrapCtx(
                realCtx, LocalFixtures.class, LocalFixtures.class.getDeclaredMethod("inMemoryMissingDdl"));
        assertThatThrownBy(() -> memExt.beforeEach(missingDdlCtx))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing.sql");

        ExtensionContext missingProjCtx = wrapCtx(
                realCtx, LocalFixtures.class, LocalFixtures.class.getDeclaredMethod("missingProjectFile"));
        assertThatThrownBy(() -> fsExt.beforeEach(missingProjCtx))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found");
    }

    private static final class NamedBytesResource extends ByteArrayResource {
        private final String name;
        private final String siblingSql;

        private NamedBytesResource(String name, String content, String siblingSql) {
            super(content.getBytes(StandardCharsets.UTF_8), name);
            this.name = name;
            this.siblingSql = siblingSql;
        }

        @Override
        public Resource createRelative(String relativePath) {
            if ("schema.sql".equals(relativePath) && siblingSql != null) {
                return new ByteArrayResource(siblingSql.getBytes(StandardCharsets.UTF_8), relativePath);
            }
            return new ClassPathResource("non-existent/" + name + "/" + relativePath);
        }
    }

    private static SdgVend proxyAnnotation(String projectFile, int rows) {
        return (SdgVend) Proxy.newProxyInstance(
                SdgVend.class.getClassLoader(),
                new Class<?>[]{SdgVend.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "projectFile" -> projectFile;
                    case "rows" -> rows;
                    case "seed" -> Long.MIN_VALUE;
                    case "tables" -> new String[0];
                    case "includeChildren" -> true;
                    case "format" -> "JSON";
                    case "project", "scenario", "serverUrl", "apiKey" -> "";
                    case "ttlSeconds" -> 0;
                    case "burnAfterUse", "skipRollback" -> false;
                    case "annotationType" -> SdgVend.class;
                    default -> null;
                }
        );
    }

    private static ParameterContext paramCtx(Parameter p) {
        return (ParameterContext) Proxy.newProxyInstance(
                ParameterContext.class.getClassLoader(),
                new Class<?>[]{ParameterContext.class},
                (proxy, method, args) -> "getParameter".equals(method.getName()) ? p : null
        );
    }

    private static ExtensionContext wrapCtx(ExtensionContext real, Class<?> cls, Method m) {
        return (ExtensionContext) Proxy.newProxyInstance(
                ExtensionContext.class.getClassLoader(),
                new Class<?>[]{ExtensionContext.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getTestClass" -> Optional.of(cls);
                    case "getRequiredTestClass" -> cls;
                    case "getTestMethod" -> Optional.ofNullable(m);
                    case "getRequiredTestMethod" -> m;
                    default -> method.invoke(real, args);
                }
        );
    }
}
