package dev.sdg.server;

import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.security.JdbcSecurityValidator;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * Stateless read-only JDBC connectivity, schema/table discovery, and FK dependency resolution service.
 */
@Service
public class LiveDatabaseService {

    /**
     * Validates the JDBC URL via {@link JdbcSecurityValidator} and opens a JDBC connection.
     */
    public Connection openValidatedConnection(String jdbcUrl, String username, String password) throws SQLException {
        JdbcSecurityValidator.validateJdbcUrl(jdbcUrl);
        return DriverManager.getConnection(jdbcUrl, username, password);
    }

    public ApiDtos.DbTestResponse testConnection(ApiDtos.DbConnectionRequest req) {
        try {
            JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        } catch (SecurityException se) {
            return new ApiDtos.DbTestResponse(false, null, null, se.getMessage());
        }
        try (Connection conn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password())) {
            var meta = conn.getMetaData();
            return new ApiDtos.DbTestResponse(true, meta.getDatabaseProductName(), meta.getDatabaseProductVersion(), null);
        } catch (SQLException e) {
            return new ApiDtos.DbTestResponse(false, null, null, JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage()));
        }
    }

    public ApiDtos.DbDiscoverResponse discoverSchemas(ApiDtos.DbConnectionRequest req) {
        JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        DialectType effective = req.dialect() != null ? req.dialect() : DialectRegistry.detectFromJdbcUrl(req.jdbcUrl());
        try (Connection conn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password())) {
            List<String> schemas = new JdbcSchemaIntrospector().discoverSchemas(conn, effective);
            return new ApiDtos.DbDiscoverResponse(schemas, null);
        } catch (SQLException e) {
            return new ApiDtos.DbDiscoverResponse(List.of(), JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage()));
        }
    }

    public ApiDtos.DbDiscoverResponse discoverTables(ApiDtos.DbConnectionRequest req) {
        JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        DialectType effective = req.dialect() != null ? req.dialect() : DialectRegistry.detectFromJdbcUrl(req.jdbcUrl());
        try (Connection conn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password())) {
            List<String> tables = new JdbcSchemaIntrospector().discoverTables(conn, effective, req.schemas());
            return new ApiDtos.DbDiscoverResponse(tables, null);
        } catch (SQLException e) {
            return new ApiDtos.DbDiscoverResponse(List.of(), JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage()));
        }
    }

    public ApiDtos.ResolveDependenciesResponse resolveTableDependencies(ApiDtos.ResolveDependenciesRequest req) {
        JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        DialectType effective = req.dialect() != null ? req.dialect() : DialectRegistry.detectFromJdbcUrl(req.jdbcUrl());
        boolean incParents = req.includeParents() == null || req.includeParents();
        boolean incChildren = Boolean.TRUE.equals(req.includeChildren());
        int depth = req.childDepth() != null ? Math.clamp(req.childDepth(), 1, 8) : 1;
        try (Connection conn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password())) {
            JdbcSchemaIntrospector.DependencyResolution res = new JdbcSchemaIntrospector().resolveTableDependencies(
                    conn, effective, req.schemas(), req.selectedTables(), incParents, incChildren, depth
            );
            return new ApiDtos.ResolveDependenciesResponse(
                    res.selectedTables(), res.addedParents(), res.addedChildren(), res.reasons(), res.allTables(), null
            );
        } catch (SQLException e) {
            return new ApiDtos.ResolveDependenciesResponse(
                    List.of(), List.of(), List.of(), Map.of(), List.of(), JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage())
            );
        }
    }
}
