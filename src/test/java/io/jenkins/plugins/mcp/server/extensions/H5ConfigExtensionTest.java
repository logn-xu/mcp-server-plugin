/*
 * The MIT License
 *
 * Copyright (c) 2026, Jenkins MCP Server Plugin contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package io.jenkins.plugins.mcp.server.extensions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import hudson.ExtensionList;
import hudson.model.User;
import hudson.security.ACL;
import io.jenkins.plugins.mcp.server.extensions.h5.H5AppConfig;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.StatelessMcpTestClient;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.jenkins.plugins.mcp.server.junit.TestUtils;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(TestCrumbIssuerMcpExtension.class)
class H5ConfigExtensionTest {
    private static final JsonMapper MAPPER = new JsonMapper();
    private static final Map<String, Object> CONFIG = Map.of(
            "target_dir", "dist",
            "archive_name", "html.tar.gz",
            "package_manager", "pnpm",
            "envs", Map.of("sit", Map.of("build_script", "build:sit")));
    private final List<JsonNode> payloads = new CopyOnWriteArrayList<>();
    private final List<String> operators = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final List<String> methods = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String previousUrl;

    @BeforeEach
    void start() throws Exception {
        previousUrl = System.getProperty(H5ConfigExtension.BASE_URL_PROPERTY);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                methods.add(exchange.getRequestMethod());
                paths.add(exchange.getRequestURI().getPath());
                String body;
                int status;
                if ("GET".equals(exchange.getRequestMethod())) {
                    String key = exchange.getRequestURI().getPath().substring("/api/v1/apps/".length());
                    body = MAPPER.writeValueAsString(Map.of("app_key", key, "revision", 1, "envs", Map.of()));
                    status = 200;
                } else if ("PATCH".equals(exchange.getRequestMethod())) {
                    String key = java.net.URLDecoder.decode(
                            exchange.getRequestURI().getPath().substring("/api/v1/apps/".length()),
                            StandardCharsets.UTF_8);
                    JsonNode input = MAPPER.readTree(exchange.getRequestBody());
                    payloads.add(input);
                    operators.add(exchange.getRequestHeaders().getFirst("x-operator"));
                    boolean dryRun =
                            "dry_run=true".equals(exchange.getRequestURI().getQuery());
                    body = MAPPER.writeValueAsString(Map.of(
                            "dry_run",
                            dryRun,
                            "changed",
                            true,
                            "app",
                            Map.of("app_key", key, "revision", 2),
                            "diff",
                            List.of(Map.of("path", "build_path", "before", "sub", "after", ".")),
                            "warnings",
                            List.of()));
                    status = 200;
                } else {
                    JsonNode input = MAPPER.readTree(exchange.getRequestBody());
                    payloads.add(input);
                    operators.add(exchange.getRequestHeaders().getFirst("x-operator"));
                    boolean dryRun =
                            "dry_run=true".equals(exchange.getRequestURI().getQuery());
                    body = MAPPER.writeValueAsString(Map.of(
                            "dry_run",
                            dryRun,
                            "changed",
                            true,
                            "app",
                            Map.of("app_key", input.path("app_key").stringValue(), "revision", 1),
                            "diff",
                            List.of(),
                            "warnings",
                            List.of()));
                    status = 201;
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        System.setProperty(
                H5ConfigExtension.BASE_URL_PROPERTY,
                "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        if (previousUrl == null) {
            System.clearProperty(H5ConfigExtension.BASE_URL_PROPERTY);
        } else {
            System.setProperty(H5ConfigExtension.BASE_URL_PROPERTY, previousUrl);
        }
        server.stop(0);
    }

    @McpClientTest
    void readerCanDiscoverQueryPreviewAndCreate(JenkinsRule jenkins, JenkinsMcpClientBuilder builder) throws Exception {
        secure(jenkins);
        try (var client = clientAs(jenkins, builder, "reader")) {
            var tools = client.listTools();
            var get = TestUtils.findToolByName(tools, "getH5Config");
            var create = TestUtils.findToolByName(tools, "createH5Config");
            assertThat(get).isNotNull();
            assertThat(create).isNotNull();
            assertThat(get.annotations().readOnlyHint()).isTrue();
            assertThat(create.annotations().readOnlyHint()).isFalse();
            JsonNode schema = MAPPER.valueToTree(create.inputSchema());
            assertThat(schema.path("required").toString())
                    .contains("projectName", "config")
                    .doesNotContain("dryRun");
            JsonNode configSchema = schema.path("properties").path("config");
            assertThat(configSchema.path("required").toString()).contains("target_dir", "archive_name");
            assertThat(configSchema.path("additionalProperties").booleanValue()).isFalse();
            assertThat(configSchema.path("properties").has("app_key")).isFalse();
            assertThat(configSchema.path("properties").has("envs")).isTrue();
            assertThat(configSchema.path("properties").path("package_manager").toString())
                    .contains("pnpm", "npm", "yarn");

            var query = client.callTool(new McpSchema.CallToolRequest(
                    "getH5Config", Map.of("projectName", "Frontend-Demo", "module", "Web")));
            assertThat(query.isError()).isFalse();
            assertThat(result(query).path("app_key").stringValue()).isEqualTo("frontend-demo:web");
            assertThat(result(query).path("revision").intValue()).isEqualTo(1);

            var preview = client.callTool(new McpSchema.CallToolRequest(
                    "createH5Config", Map.of("projectName", "Frontend-Demo", "config", CONFIG)));
            assertThat(preview.isError()).isFalse();
            assertThat(result(preview).path("dry_run").booleanValue()).isTrue();
            var write = client.callTool(new McpSchema.CallToolRequest(
                    "createH5Config",
                    Map.of(
                            "projectName",
                            "Frontend-Demo",
                            "config",
                            CONFIG,
                            "dryRun",
                            false,
                            "changeNote",
                            "initial")));
            assertThat(write.isError()).isFalse();
            assertThat(result(write).path("dry_run").booleanValue()).isFalse();
            assertThat(result(write).has("warnings")).isTrue();
            assertThat(result(write).has("diff")).isTrue();
            assertThat(payloads).hasSize(2);
            assertThat(payloads.get(1).path("change_note").stringValue()).isEqualTo("initial");
            assertThat(operators).containsExactly("reader", "reader");
            assertThat(jenkins.jenkins.getItem("Frontend-Demo")).isNull();
            assertThat(jenkins.jenkins.getQueue().getItems()).isEmpty();

            for (Map<String, Object> invalid : List.of(
                    Map.<String, Object>of("target_dir", "dist"),
                    Map.<String, Object>of("target_dir", "dist", "archive_name", "html.tar.gz", "app_key", "spoofed"),
                    Map.<String, Object>of(
                            "target_dir",
                            "dist",
                            "archive_name",
                            "html.tar.gz",
                            "envs",
                            Map.of("sit", Map.of("unknown", "value"))),
                    Map.<String, Object>of(
                            "target_dir", "dist", "archive_name", "html.tar.gz", "package_manager", "bad"))) {
                assertThat(client.callTool(new McpSchema.CallToolRequest(
                                        "createH5Config", Map.of("projectName", "frontend-demo", "config", invalid)))
                                .isError())
                        .as("invalid config: %s", invalid)
                        .isTrue();
            }
            assertThat(payloads).hasSize(2);
            // Ordinary reader must not see or call admin-only updateH5Config.
            assertThat(TestUtils.findToolByName(tools, "updateH5Config")).isNull();
            assertThat(client.callTool(new McpSchema.CallToolRequest(
                                    "updateH5Config",
                                    Map.of("projectName", "Frontend-Demo", "patch", Map.of("target_dir", "dist"))))
                            .isError())
                    .isTrue();
            assertThat(payloads).hasSize(2);
        }
    }

    @McpClientTest
    void adminCanDiscoverPreviewAndUpdateH5Config(JenkinsRule jenkins, JenkinsMcpClientBuilder builder)
            throws Exception {
        secure(jenkins);
        try (var client = clientAs(jenkins, builder, "admin")) {
            var tools = client.listTools();
            var update = TestUtils.findToolByName(tools, "updateH5Config");
            assertThat(update).isNotNull();
            assertThat(update.annotations().readOnlyHint()).isFalse();
            assertThat(update.annotations().destructiveHint()).isTrue();
            JsonNode schema = MAPPER.valueToTree(update.inputSchema());
            assertThat(schema.path("required").toString())
                    .contains("projectName", "patch")
                    .doesNotContain("dryRun", "expectedRevision", "module", "changeNote");

            var preview = client.callTool(new McpSchema.CallToolRequest(
                    "updateH5Config",
                    Map.of(
                            "projectName",
                            "Frontend-Demo",
                            "module",
                            "Web",
                            "patch",
                            Map.of("build_path", ".", "target_dir", "ecny-h5"))));
            assertThat(preview.isError()).isFalse();
            assertThat(result(preview).path("dry_run").booleanValue()).isTrue();
            assertThat(result(preview).path("app").path("app_key").stringValue())
                    .isEqualTo("frontend-demo:web");

            var write = client.callTool(new McpSchema.CallToolRequest(
                    "updateH5Config",
                    Map.of(
                            "projectName",
                            "Frontend-Demo",
                            "patch",
                            Map.of("build_path", ".", "target_dir", "ecny-h5"),
                            "expectedRevision",
                            1,
                            "dryRun",
                            false,
                            "changeNote",
                            "fix tar")));
            assertThat(write.isError()).isFalse();
            assertThat(result(write).path("dry_run").booleanValue()).isFalse();
            assertThat(result(write).path("changed").booleanValue()).isTrue();
            assertThat(methods).containsExactly("PATCH", "PATCH");
            assertThat(payloads).hasSize(2);
            assertThat(payloads.get(1).path("expected_revision").intValue()).isEqualTo(1);
            assertThat(payloads.get(1).path("change_note").stringValue()).isEqualTo("fix tar");
            assertThat(operators).containsExactly("admin", "admin");

            // Invalid patch rejected before reaching HTTP backend.
            for (Map<String, Object> badArgs : List.of(
                    Map.<String, Object>of("projectName", "frontend-demo", "patch", Map.of()),
                    Map.<String, Object>of("projectName", "frontend-demo", "patch", Map.of("app_key", "other")),
                    Map.<String, Object>of(
                            "projectName",
                            "frontend-demo",
                            "patch",
                            Map.of("target_dir", "dist"),
                            "expectedRevision",
                            0))) {
                assertThat(client.callTool(new McpSchema.CallToolRequest("updateH5Config", badArgs))
                                .isError())
                        .as("invalid update args: %s", badArgs)
                        .isTrue();
            }
            assertThat(payloads).hasSize(2);
        }
    }

    @McpClientTest
    void anonymousAndUsersWithoutReadCannotSeeOrCallEitherTool(JenkinsRule jenkins, JenkinsMcpClientBuilder builder)
            throws Exception {
        secure(jenkins);
        for (String user : List.of("no-read", "")) {
            secure(jenkins, user.isEmpty());
            try (var client = clientAs(jenkins, builder, user)) {
                for (String name : List.of("getH5Config", "createH5Config", "updateH5Config")) {
                    assertThat(TestUtils.findToolByName(client.listTools(), name))
                            .isNull();
                    assertThat(client.callTool(new McpSchema.CallToolRequest(
                                            name,
                                            Map.of(
                                                    "projectName",
                                                    "frontend-demo",
                                                    "config",
                                                    CONFIG,
                                                    "patch",
                                                    Map.of("target_dir", "dist"))))
                                    .isError())
                            .isTrue();
                }
            }
        }
        assertThat(paths).isEmpty();
    }

    @Test
    @WithJenkins
    void statelessHonorsPermissionsAndAuditIdentity(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        for (String user : List.of("admin", "reader")) {
            try (var client = new StatelessMcpTestClient(jenkins, basicAuth(user))) {
                assertThat(TestUtils.findToolByName(client.listTools(), "getH5Config"))
                        .isNotNull();
                assertThat(TestUtils.findToolByName(client.listTools(), "createH5Config"))
                        .isNotNull();
                assertThat(client.callTool("getH5Config", Map.of("projectName", "frontend-demo"))
                                .isError())
                        .isFalse();
                var created = client.callTool(
                        "createH5Config", Map.of("projectName", "frontend-demo", "config", CONFIG, "dryRun", false));
                assertThat(created.isError()).isFalse();
                assertThat(result(created).path("dry_run").booleanValue()).isFalse();
                if ("admin".equals(user)) {
                    assertThat(TestUtils.findToolByName(client.listTools(), "updateH5Config"))
                            .isNotNull();
                    var updated = client.callTool(
                            "updateH5Config",
                            Map.of(
                                    "projectName",
                                    "frontend-demo",
                                    "patch",
                                    Map.of("target_dir", "dist"),
                                    "expectedRevision",
                                    1,
                                    "dryRun",
                                    false));
                    assertThat(updated.isError()).isFalse();
                    assertThat(result(updated).path("dry_run").booleanValue()).isFalse();
                } else {
                    assertThat(TestUtils.findToolByName(client.listTools(), "updateH5Config"))
                            .isNull();
                    assertThat(client.callTool(
                                            "updateH5Config",
                                            Map.of(
                                                    "projectName",
                                                    "frontend-demo",
                                                    "patch",
                                                    Map.of("target_dir", "dist")))
                                    .isError())
                            .isTrue();
                }
            }
        }
        for (String user : List.of("no-read", "")) {
            secure(jenkins, user.isEmpty());
            try (var denied = new StatelessMcpTestClient(jenkins, user.isEmpty() ? null : basicAuth(user))) {
                for (String name : List.of("getH5Config", "createH5Config", "updateH5Config")) {
                    assertThat(TestUtils.findToolByName(denied.listTools(), name))
                            .isNull();
                    assertThat(denied.callTool(
                                            name,
                                            Map.of(
                                                    "projectName",
                                                    "frontend-demo",
                                                    "config",
                                                    CONFIG,
                                                    "patch",
                                                    Map.of("target_dir", "dist")))
                                    .isError())
                            .isTrue();
                }
            }
        }
        assertThat(paths).hasSize(5);
        assertThat(operators).containsExactly("admin", "admin", "reader");
    }

    @Test
    @WithJenkins
    void directCallsCheckPermissionsBeforeInputAndServiceConfiguration(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        System.clearProperty(H5ConfigExtension.BASE_URL_PROPERTY);
        var extension = ExtensionList.lookupSingleton(H5ConfigExtension.class);
        for (String user : List.of("no-read", "")) {
            secure(jenkins, user.isEmpty());
            try (var ignored = ACL.as2(
                    user.isEmpty()
                            ? Jenkins.ANONYMOUS2
                            : User.getById(user, true).impersonate2())) {
                assertThatThrownBy(() -> extension.getH5Config(null, null)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> extension.createH5Config(null, null, null, null, null))
                        .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> extension.updateH5Config(null, null, null, null, null, null))
                        .isInstanceOf(AccessDeniedException.class);
            }
        }
        try (var ignored = ACL.as2(User.getById("reader", true).impersonate2())) {
            assertThatThrownBy(() -> extension.updateH5Config(null, null, null, null, null, null))
                    .isInstanceOf(AccessDeniedException.class);
        }
        for (String user : List.of("admin", "reader")) {
            try (var ignored = ACL.as2(User.getById(user, true).impersonate2())) {
                assertThatThrownBy(() -> extension.getH5Config("frontend-demo", null))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("not configured");
                assertThatThrownBy(() -> extension.createH5Config("frontend-demo", config(), null, false, null))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("not configured");
                if ("admin".equals(user)) {
                    assertThatThrownBy(() -> extension.updateH5Config(
                                    "frontend-demo", Map.of("target_dir", "dist"), null, 1, false, null))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("not configured");
                }
            }
        }
        assertThat(paths).isEmpty();
    }

    @Test
    @WithJenkins
    void validatesKeyAndRequiredInputsAndUsesLocaleIndependentLowercase(JenkinsRule jenkins) throws Exception {
        var extension = ExtensionList.lookupSingleton(H5ConfigExtension.class);
        for (String name : List.of("", " ", "folder/job", "job:module", "../job", "job?key", "x".repeat(192))) {
            assertThatThrownBy(() -> extension.getH5Config(name, null)).isInstanceOf(IllegalArgumentException.class);
        }
        for (String module : List.of("", " ", "../module", "module:other", "x".repeat(191))) {
            assertThatThrownBy(() -> extension.getH5Config("project", module))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> extension.createH5Config("frontend-demo", null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> extension.createH5Config("frontend-demo", config(), null, null, "x".repeat(513)))
                .isInstanceOf(IllegalArgumentException.class);
        var blank = MAPPER.convertValue(Map.of("target_dir", " ", "archive_name", "html.tar.gz"), H5AppConfig.class);
        assertThatThrownBy(() -> extension.createH5Config("frontend-demo", blank, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(paths).isEmpty();
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertThat(extension.getH5Config("FRONTEND-I", "WEB")).containsEntry("app_key", "frontend-i:web");
        } finally {
            Locale.setDefault(previous);
        }
        assertThat(extension.createH5Config("frontend-demo", config(), null, null, null))
                .containsEntry("dry_run", true);
        assertThatThrownBy(() -> extension.updateH5Config("frontend-demo", null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> extension.updateH5Config("frontend-demo", Map.of(), null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        extension.updateH5Config("frontend-demo", Map.of("target_dir", "dist"), null, 0, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> extension.updateH5Config(
                        "frontend-demo", Map.of("target_dir", "dist"), null, null, null, "x".repeat(513)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(extension.updateH5Config("frontend-demo", Map.of("target_dir", "dist"), null, null, null, null))
                .containsEntry("dry_run", true);
    }

    private static JsonNode result(McpSchema.CallToolResult result) {
        assertThat(result.structuredContent()).isNotNull();
        return MAPPER.valueToTree(result.structuredContent());
    }

    private static H5AppConfig config() {
        return MAPPER.convertValue(CONFIG, H5AppConfig.class);
    }

    private static String basicAuth(String user) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + user).getBytes(StandardCharsets.UTF_8));
    }

    private static McpSyncClient clientAs(JenkinsRule jenkins, JenkinsMcpClientBuilder builder, String user) {
        return builder.jenkins(jenkins)
                .requestCustomizer((request, method, endpoint, body, context) -> {
                    if (!user.isEmpty()) {
                        request.setHeader("Authorization", basicAuth(user));
                    }
                })
                .build();
    }

    private static void secure(JenkinsRule jenkins) throws Exception {
        secure(jenkins, true);
    }

    private static void secure(JenkinsRule jenkins, boolean anonymousReadable) throws Exception {
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ)
                .everywhere()
                .to(anonymousReadable ? new String[] {"reader", "anonymous"} : new String[] {"reader"}));
        jenkins.jenkins.save();
    }
}
