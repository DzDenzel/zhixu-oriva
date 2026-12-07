package com.oriva.app.setup;

import com.oriva.common.DeploymentMetadataProvider;
import com.oriva.common.ServerVersionResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 个人后端只读实例元数据提供者：直接只读查询 {@code deployment_instance}，不依赖 {@code AuthService} 以确保 Spring Bean 依赖单向无环。
 */
@Component
public class DeploymentMetadataService implements DeploymentMetadataProvider {

    private final JdbcTemplate jdbc;
    private final boolean deploymentEnabled;
    private final String version;
    private final InstanceIdentityService identityService;

    @Autowired
    public DeploymentMetadataService(
            JdbcTemplate jdbc,
            @Value("${oriva.deployment.enabled:false}") boolean deploymentEnabled,
            @Value("${oriva.version:}") String version,
            @Autowired(required = false) BuildProperties buildProperties,
            @Autowired(required = false) InstanceIdentityService identityService) {
        this.jdbc = jdbc;
        this.deploymentEnabled = deploymentEnabled;
        this.version = ServerVersionResolver.resolve(version, buildProperties, DeploymentMetadataService.class);
        this.identityService = identityService;
    }

    public DeploymentMetadataService(
            JdbcTemplate jdbc,
            boolean deploymentEnabled,
            String version,
            InstanceIdentityService identityService) {
        this(jdbc, deploymentEnabled, version, null, identityService);
    }

    public DeploymentMetadataService(
            JdbcTemplate jdbc,
            boolean deploymentEnabled,
            String version) {
        this(jdbc, deploymentEnabled, version, null, null);
    }

    @Override
    public DeploymentMetadata getMetadata() {
        try {
            if (identityService != null) {
                var id = identityService.ensureIdentity();
                Map<String, Object> row = jdbc.queryForMap(
                        "SELECT instance_label FROM deployment_instance WHERE id = 1");
                String label = id.initialized()
                        ? id.instanceLabel()
                        : (row.get("instance_label") instanceof String text && !text.isBlank() ? text : null);
                return new DeploymentMetadata(
                        label,
                        deploymentEnabled,
                        id.initialized(),
                        id.ownerUserId(),
                        version,
                        id.instanceId(),
                        id.relocationPublicKey());
            }
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT initialized, instance_label, owner_user_id FROM deployment_instance WHERE id = 1");
            boolean initialized = toBoolean(row.get("initialized"));
            Object rawLabel = row.get("instance_label");
            String label = rawLabel instanceof String text && !text.isBlank() ? text : null;
            Object rawOwner = row.get("owner_user_id");
            Long ownerUserId = rawOwner instanceof Number number ? number.longValue() : null;
            return new DeploymentMetadata(label, deploymentEnabled, initialized, ownerUserId, version);
        } catch (Exception ignored) {
            // Never expose JDBC or persistence diagnostics through metadata snapshots.
            return new DeploymentMetadata(null, deploymentEnabled, false, null, version);
        }
    }

    private static boolean toBoolean(Object value) {
        return Boolean.TRUE.equals(value) || (value instanceof Number number && number.intValue() != 0);
    }
}
