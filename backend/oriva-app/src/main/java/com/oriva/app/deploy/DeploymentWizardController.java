package com.oriva.app.deploy;

import com.oriva.common.ApiResponse;
import com.oriva.common.auth.RequireActiveDevice;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 一键引导部署与域名迁移配置渲染端点（纯内存确定性校验与模板渲染，零出站网络/DNS/磁盘/子进程 I/O，§4.2）。
 */
@RestController
@RequestMapping("/api/v1/deployment/wizard")
public class DeploymentWizardController {

    @RequireActiveDevice
    @PostMapping("/render")
    public ApiResponse<WizardRenderResult> render(@Valid @RequestBody WizardRenderRequest req) {
        var v = DeploymentWizardValidator.validate(
                req.getTopology(),
                req.getDomain(),
                req.getLanHost(),
                req.getPort(),
                req.getExternalHttpsPort(),
                req.getProjectName(),
                req.getTimezone(),
                req.getMavenMirrorUrl()
        );

        String canonicalOrigin = buildCanonicalOrigin(v);
        String connectUri = "oriva://connect?url=" + URLEncoder.encode(canonicalOrigin, StandardCharsets.UTF_8);

        StringBuilder env = new StringBuilder();
        env.append("COMPOSE_PROJECT_NAME=").append(v.projectName()).append("\n");
        env.append("TZ=").append(v.timezone()).append("\n");
        env.append("ORIVA_DEPLOYMENT_ENABLED=true\n");
        env.append("ORIVA_PORT=").append(v.port()).append("\n");
        if ("PUBLIC_CADDY_HTTPS".equals(v.topology())) {
            env.append("ORIVA_DOMAIN=").append(v.domain()).append("\n");
        } else if ("EXTERNAL_REVERSE_PROXY".equals(v.topology())) {
            env.append("ORIVA_EXTERNAL_ORIGIN=").append(canonicalOrigin).append("\n");
        } else {
            env.append("ORIVA_LAN_HOST=").append(v.lanHost()).append("\n");
        }
        if (v.mavenMirrorUrl() != null) {
            env.append("ORIVA_MAVEN_MIRROR=").append(v.mavenMirrorUrl()).append("\n");
        }

        String caddyfileSnippet = "PUBLIC_CADDY_HTTPS".equals(v.topology())
                ? buildCaddySnippet(v.domain())
                : null;
        String nginxSseSnippet = "EXTERNAL_REVERSE_PROXY".equals(v.topology())
                ? buildNginxSnippet(v.domain(), v.port(), v.externalHttpsPort())
                : null;

        String posixCommand = buildPosixCommand(v);
        String powershellCommand = buildPowershellCommand(v);

        return ApiResponse.ok(new WizardRenderResult(
                canonicalOrigin,
                connectUri,
                env.toString(),
                caddyfileSnippet,
                nginxSseSnippet,
                posixCommand,
                powershellCommand
        ));
    }

    private static String buildCanonicalOrigin(DeploymentWizardValidator.ValidatedWizardInput v) {
        if ("LAN_HTTP".equals(v.topology())) {
            return "http://" + v.lanUrlHost() + ":" + v.port();
        }
        if ("EXTERNAL_REVERSE_PROXY".equals(v.topology()) && v.externalHttpsPort() != 443) {
            return "https://" + v.domain() + ":" + v.externalHttpsPort();
        }
        return "https://" + v.domain();
    }

    private static String buildCaddySnippet(String domain) {
        return domain + " {\n"
                + "    reverse_proxy backend:8080 {\n"
                + "        flush_interval -1\n"
                + "    }\n"
                + "    header {\n"
                + "        X-Content-Type-Options nosniff\n"
                + "        Referrer-Policy no-referrer\n"
                + "    }\n"
                + "    log {\n"
                + "        output discard\n"
                + "        format filter {\n"
                + "            wrap json\n"
                + "            fields {\n"
                + "                request>uri query {\n"
                + "                    delete *\n"
                + "                }\n"
                + "                request>headers>Authorization delete\n"
                + "            }\n"
                + "        }\n"
                + "    }\n"
                + "}\n";
    }

    private static String buildNginxSnippet(String domain, int port, int httpsPort) {
        return "log_format oriva_sanitized '$remote_addr - [$time_local] \"$request_method $uri $server_protocol\" $status $body_bytes_sent';\n\n"
                + "server {\n"
                + "    listen " + httpsPort + " ssl http2;\n"
                + "    server_name " + domain + ";\n"
                + "    access_log /var/log/nginx/oriva_access.log oriva_sanitized;\n\n"
                + "    location /api/v1/events {\n"
                + "        proxy_pass http://127.0.0.1:" + port + ";\n"
                + "        proxy_http_version 1.1;\n"
                + "        proxy_set_header Connection '';\n"
                + "        proxy_set_header Host $host;\n"
                + "        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;\n"
                + "        proxy_set_header X-Forwarded-Proto $scheme;\n"
                + "        proxy_buffering off;\n"
                + "        proxy_cache off;\n"
                + "        chunked_transfer_encoding on;\n"
                + "        proxy_read_timeout 1900s;\n"
                + "    }\n\n"
                + "    location / {\n"
                + "        proxy_pass http://127.0.0.1:" + port + ";\n"
                + "        proxy_set_header Host $host;\n"
                + "        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;\n"
                + "        proxy_set_header X-Forwarded-Proto $scheme;\n"
                + "    }\n"
                + "}\n";
    }

    private static String buildPosixCommand(DeploymentWizardValidator.ValidatedWizardInput v) {
        StringBuilder cmd = new StringBuilder("sh deploy/install.sh");
        cmd.append(" --topology ").append(v.topology());
        cmd.append(" --project ").append(v.projectName());
        cmd.append(" --tz ").append(v.timezone());
        cmd.append(" --port ").append(v.port());
        if ("LAN_HTTP".equals(v.topology())) {
            cmd.append(" --lan-host '").append(v.lanHost()).append("'");
        } else {
            cmd.append(" --domain ").append(v.domain());
        }
        if (v.mavenMirrorUrl() != null) {
            cmd.append(" --maven-mirror '").append(v.mavenMirrorUrl()).append("'");
        }
        return cmd.toString();
    }

    private static String buildPowershellCommand(DeploymentWizardValidator.ValidatedWizardInput v) {
        StringBuilder cmd = new StringBuilder("powershell -ExecutionPolicy Bypass -File .\\deploy\\install.ps1");
        cmd.append(" -Topology ").append(v.topology());
        cmd.append(" -ProjectName ").append(v.projectName());
        cmd.append(" -Timezone ").append(v.timezone());
        cmd.append(" -Port ").append(v.port());
        if ("LAN_HTTP".equals(v.topology())) {
            cmd.append(" -LanHost '").append(v.lanHost()).append("'");
        } else {
            cmd.append(" -Domain ").append(v.domain());
        }
        if (v.mavenMirrorUrl() != null) {
            cmd.append(" -MavenMirrorUrl '").append(v.mavenMirrorUrl()).append("'");
        }
        return cmd.toString();
    }

    public static class WizardRenderRequest {
        @NotBlank(message = "部署拓扑不能为空")
        private String topology;
        private String domain;
        private String lanHost;
        private Integer port;
        private Integer externalHttpsPort;
        private String projectName;
        private String timezone;
        private String mavenMirrorUrl;

        public String getTopology() { return topology; }
        public void setTopology(String topology) { this.topology = topology; }
        public String getDomain() { return domain; }
        public void setDomain(String domain) { this.domain = domain; }
        public String getLanHost() { return lanHost; }
        public void setLanHost(String lanHost) { this.lanHost = lanHost; }
        public Integer getPort() { return port; }
        public void setPort(Integer port) { this.port = port; }
        public Integer getExternalHttpsPort() { return externalHttpsPort; }
        public void setExternalHttpsPort(Integer externalHttpsPort) { this.externalHttpsPort = externalHttpsPort; }
        public String getProjectName() { return projectName; }
        public void setProjectName(String projectName) { this.projectName = projectName; }
        public String getTimezone() { return timezone; }
        public void setTimezone(String timezone) { this.timezone = timezone; }
        public String getMavenMirrorUrl() { return mavenMirrorUrl; }
        public void setMavenMirrorUrl(String mavenMirrorUrl) { this.mavenMirrorUrl = mavenMirrorUrl; }
    }

    public record WizardRenderResult(
            String canonicalOrigin,
            String connectUri,
            String envSnippet,
            String caddyfileSnippet,
            String nginxSseSnippet,
            String posixCommand,
            String powershellCommand
    ) {
    }
}
