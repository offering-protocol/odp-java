package org.offeringprotocol.odp.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.offeringprotocol.odp.core.OdpResponseLimitException;

class ApacheTlsTest {
    @TempDir
    Path directory;

    @Test
    void resolvesRedirectedOpenApiWithinItsByteBudget() throws Exception {
        SSLContext context = testContext();
        var server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        var source = new AtomicInteger();
        var targets = new AtomicInteger();
        var unexpected = new AtomicInteger();
        var size = new AtomicInteger();
        var streamed = new AtomicBoolean();
        String origin = "https://localhost:" + server.getAddress().getPort();
        var policies = List.of("", "no-store", "private", "max-age=0", "max-age=600");
        server.createContext("/schema", exchange -> {
            int index = source.getAndIncrement();
            String policy = policies.get((index / 2) % policies.size());
            if (!policy.isEmpty()) exchange.getResponseHeaders().add("Cache-Control", policy);
            exchange.getResponseHeaders().add("Location", index % 2 == 0 ? "/spec/a" : "/spec/b");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/spec/", exchange -> {
            targets.incrementAndGet();
            if (exchange.getRequestHeaders().containsKey("If-None-Match")) unexpected.incrementAndGet();
            String doc = """
                    {"openapi":"3.1.0","info":{"title":"%s","version":"1"},"servers":[{"url":"./orders"},{"url":"https://orders.example"}],
                    "paths":{"/order":{"post":{"operationId":"order","responses":{"200":{"description":"ok"}}}}}}
                    """.formatted(exchange.getRequestURI().getPath());
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Cache-Control", "max-age=600");
            exchange.getResponseHeaders().add("ETag", "\"doc\"");
            int length = size.get();
            byte[] document = doc.getBytes(StandardCharsets.UTF_8);
            byte[] padding = " ".repeat(8192).getBytes(StandardCharsets.US_ASCII);
            exchange.sendResponseHeaders(200, streamed.get() ? 0 : length);
            try (var output = exchange.getResponseBody()) {
                output.flush();
                output.write(document);
                for (int remaining = length - document.length; remaining > 0; remaining -= padding.length) {
                    output.write(padding, 0, Math.min(remaining, padding.length));
                }
            }
        });
        server.createContext("/", exchange -> {
            unexpected.incrementAndGet();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try (var http = ApacheTransport.createClient(context)) {
            var supporting = new ApacheTransport(true, http);
            var client = OdpServiceClient.create(
                    URI.create(origin),
                    request -> Responses.ok(
                            request,
                            request.uri().getPath().equals("/.well-known/odp")
                                    ? Responses.SERVICE_DOCUMENT
                                    : """
                    {"odp_version":"1.0","id":"gpu","name":"GPU","actions":[{"id":"buy","rel":"purchase","authentication":"not-required","openapi":{"url":"%s/schema","operation_id":"order"}}]}
                    """.formatted(origin)),
                    supporting);
            for (boolean chunked : new boolean[] {false, true}) {
                streamed.set(chunked);
                size.set(1_048_576);
                for (int index = 0; index < policies.size() * 2; index++) {
                    var result = client.resolveAction("gpu", "buy", null);
                    assertEquals("order", result.operation().get("operationId").asString());
                    var document = result.openApiDocument();
                    assertEquals(
                            index % 2 == 0 ? "/spec/a" : "/spec/b",
                            document.at("/info/title").asString());
                    assertEquals("./orders", document.at("/servers/0/url").asString());
                    assertEquals(
                            "https://orders.example",
                            document.at("/servers/1/url").asString());
                }
                for (int length : new int[] {1_048_577, 9_389_147}) {
                    size.set(length);
                    assertThrows(OdpResponseLimitException.class, () -> client.resolveAction("gpu", "buy", null));
                }
            }
            assertEquals(0, unexpected.get());
            assertEquals(2 * (policies.size() * 2 + 2), source.get());
            assertEquals(source.get(), targets.get());
        } finally {
            server.stop(0);
        }
    }

    private SSLContext testContext() throws Exception {
        Path store = directory.resolve("server.p12");
        Path output = directory.resolve("keytool.log");
        String keytool =
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process process = new ProcessBuilder(
                        keytool,
                        "-genkeypair",
                        "-alias",
                        "server",
                        "-keyalg",
                        "RSA",
                        "-keystore",
                        store.toString(),
                        "-storetype",
                        "PKCS12",
                        "-storepass",
                        "test-only",
                        "-dname",
                        "CN=localhost",
                        "-ext",
                        "SAN=dns:localhost",
                        "-validity",
                        "1",
                        "-noprompt")
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), Files.readString(output));
        } finally {
            process.destroyForcibly();
        }
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            keys.load(input, "test-only".toCharArray());
        }
        var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, "test-only".toCharArray());
        var trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(keys);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);
        return context;
    }

    @Test
    void verifiesCertificateHostnameWhileConnectingToPinnedAddress() throws Exception {
        SSLContext context = testContext();
        var server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try (var client = ApacheTransport.createClient(context)) {
            var transport = new ApacheTransport(true, client);
            int port = server.getAddress().getPort();
            var valid = HttpRequest.newBuilder(URI.create("https://localhost:" + port + "/"))
                    .build();
            assertEquals(204, transport.send(valid).statusCode());
            var mismatch = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/"))
                    .build();
            assertThrows(IOException.class, () -> transport.send(mismatch));
            assertThrows(
                    IOException.class,
                    () -> OdpServiceClient.localDevelopmentTransport().send(valid));
        } finally {
            server.stop(0);
        }
    }
}
