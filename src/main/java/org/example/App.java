package org.example;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

public class App {
    private static final String DB_URL =
            System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:5454/currency");
    private static final String DB_USER =
            System.getenv().getOrDefault("DB_USER", "postgres");
    private static final String DB_PASSWORD =
            System.getenv().getOrDefault("DB_PASSWORD", "123");

    public static void main(String[] args) throws Exception {
        initDb();
        updateRates();

        HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
        server.createContext("/rates", App::handleRates);
        server.start();
        System.out.println("Server started on http://localhost:8080");
    }

    static Connection getConnection() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
    }

    static void initDb() throws SQLException {
        try (Connection c = getConnection();
             Statement st = c.createStatement()) {
            st.execute("""
        CREATE TABLE IF NOT EXISTS currency_rate (
          code VARCHAR(16) PRIMARY KEY,
          rub_rate DOUBLE PRECISION NOT NULL,
          updated_at TIMESTAMP NOT NULL
        )""");
        }
    }

    static void updateRates() {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://www.cbr-xml-daily.ru/daily_json.js"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();

            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return;

            JsonNode valute = new ObjectMapper().readTree(resp.body()).path("Valute");
            if (valute.isMissingNode() || valute.isNull()) return;

            Map<String, Double> rates = new HashMap<>();
            rates.put("RUB", 1.0);
            rates.put("USD", readRate(valute, "USD"));
            rates.put("EUR", readRate(valute, "EUR"));
            rates.put("ETB", readRate(valute, "ETB"));

            saveAll(rates, LocalDateTime.now());
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    static double readRate(JsonNode valute, String code) {
        JsonNode n = valute.path(code).path("Value");
        if (n.isMissingNode() && n.isNull() && !n.isNumber()) {
            throw new IllegalStateException("Invalid rate for " + code);
        }
        return n.doubleValue();
    }

    static void saveAll(Map<String, Double> rates, LocalDateTime time) throws SQLException {
        try (Connection c = getConnection();
             PreparedStatement ps = c.prepareStatement("""
           INSERT INTO currency_rate(code, rub_rate, updated_at)
           VALUES (?, ?, ?)
           ON CONFLICT(code) DO UPDATE SET
             rub_rate = excluded.rub_rate,
             updated_at = excluded.updated_at """)) {
            for (var e : rates.entrySet()) {
                ps.setString(1, e.getKey());
                ps.setDouble(2, e.getValue());
                ps.setObject(3, time); // PostgreSQL TIMESTAMP
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }
    static void handleRates(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            if ("GET".equals(ex.getRequestMethod()) && "/rates".equals(path)) {
                sendJson(ex, 200, toJson(findAll()));
                return;
            }
            if ("GET".equals(ex.getRequestMethod()) && path.startsWith("/rates/")) {
                String code = path.substring("/rates/".length()).toUpperCase();
                Map<String, Object> one = findOne(code);
                if (one == null) {
                    sendJson(ex, 404, "{\"error\":\"not found\"}");
                } else {
                    sendJson(ex, 200, toJson(one));
                }
                return;
            }
            sendJson(ex, 404, "{\"error\":\"not found\"}");
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"internal\"}");
        }
    }

    static Map<String, Double> findAll() throws SQLException {
        Map<String, Double> out = new HashMap<>();
        try (Connection c = getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT code, rub_rate FROM currency_rate")) {
            while (rs.next()) out.put(rs.getString("code"), rs.getDouble("rub_rate"));
        }
        return out;
    }

    static Map<String, Object> findOne(String code) throws SQLException {
        try (Connection c = getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT code, rub_rate, updated_at FROM currency_rate WHERE code = ?")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return Map.of(
                        "code", rs.getString("code"),
                        "rub_rate", rs.getDouble("rub_rate"),
                        "updated_at", rs.getObject("updated_at", LocalDateTime.class).toString()
                );
            }
        }
    }

    static String toJson(Object obj) throws IOException {
        return new ObjectMapper().writeValueAsString(obj);
    }

    static void sendJson(HttpExchange ex, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}