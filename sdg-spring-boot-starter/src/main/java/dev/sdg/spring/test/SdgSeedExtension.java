package dev.sdg.spring.test;

import dev.sdg.spring.SdgSeedingService;
import org.junit.jupiter.api.extension.*;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import javax.sql.DataSource;
import java.util.Arrays;
import java.util.List;

/**
 * JUnit 5 extension backing {@link SdgSeed}. Supports both class-level and method-level seeding
 * with automatic surgical rollback via SDG's PK manifest.
 */
public class SdgSeedExtension implements BeforeAllCallback, AfterAllCallback, BeforeEachCallback, AfterEachCallback {

    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace.create(SdgSeedExtension.class);
    private static final String CLASS_RECEIPT_KEY = "sdg.class.receipt";
    private static final String METHOD_RECEIPT_KEY = "sdg.method.receipt";

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        SdgSeed ann = context.getRequiredTestClass().getAnnotation(SdgSeed.class);
        if (ann == null) return;
        SdgSeedingService.SeedReceipt receipt = runSeed(context, ann);
        context.getStore(NAMESPACE).put(CLASS_RECEIPT_KEY, new StoredSeed(ann, receipt));
    }

    @Override
    public void afterAll(ExtensionContext context) throws Exception {
        StoredSeed stored = context.getStore(NAMESPACE).remove(CLASS_RECEIPT_KEY, StoredSeed.class);
        if (stored != null && stored.annotation().rollbackAfter()) {
            runRollback(context, stored.annotation(), stored.receipt());
        }
    }

    @Override
    public void beforeEach(ExtensionContext context) throws Exception {
        SdgSeed ann = context.getRequiredTestMethod().getAnnotation(SdgSeed.class);
        if (ann == null) return;
        SdgSeedingService.SeedReceipt receipt = runSeed(context, ann);
        context.getStore(NAMESPACE).put(METHOD_RECEIPT_KEY, new StoredSeed(ann, receipt));
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        StoredSeed stored = context.getStore(NAMESPACE).remove(METHOD_RECEIPT_KEY, StoredSeed.class);
        if (stored != null && stored.annotation().rollbackAfter()) {
            runRollback(context, stored.annotation(), stored.receipt());
        }
    }

    private SdgSeedingService.SeedReceipt runSeed(ExtensionContext context, SdgSeed ann) throws Exception {
        ApplicationContext appCtx = SpringExtension.getApplicationContext(context);
        DataSource ds = resolveDataSource(appCtx, ann);
        SdgSeedingService service = resolveSeedingService(appCtx);

        Long seedOverride = ann.seed() == Long.MIN_VALUE ? null : ann.seed();
        List<String> schemas = Arrays.stream(ann.schemas()).filter(s -> !s.isBlank()).toList();
        SdgSeedingService.SeedOptions opts = new SdgSeedingService.SeedOptions(
                seedOverride, ann.loadMode(), ann.introspectLive(), schemas, ann.allowProdOverride(), ann.bulkLoadMode()
        );
        return service.seed(ds, ann.project(), opts);
    }

    private void runRollback(ExtensionContext context, SdgSeed ann, SdgSeedingService.SeedReceipt receipt) throws Exception {
        ApplicationContext appCtx = SpringExtension.getApplicationContext(context);
        DataSource ds = resolveDataSource(appCtx, ann);
        SdgSeedingService service = resolveSeedingService(appCtx);
        service.rollback(ds, receipt);
    }

    private static DataSource resolveDataSource(ApplicationContext ctx, SdgSeed ann) {
        if (ann.dataSourceBean() != null && !ann.dataSourceBean().isBlank()) {
            return ctx.getBean(ann.dataSourceBean(), DataSource.class);
        }
        return ctx.getBean(DataSource.class);
    }

    private static SdgSeedingService resolveSeedingService(ApplicationContext ctx) {
        if (ctx.getBeanNamesForType(SdgSeedingService.class).length > 0) {
            return ctx.getBean(SdgSeedingService.class);
        }
        return new SdgSeedingService();
    }

    private record StoredSeed(SdgSeed annotation, SdgSeedingService.SeedReceipt receipt) {}
}
